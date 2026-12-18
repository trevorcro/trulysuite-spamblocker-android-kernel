package org.unifiedhub.truly_telephony

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Telephony
import android.telephony.SubscriptionManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * What the phone's own texts and calls honour of the app's settings (the
 * user asked, 2026-09-30), told by Dart (services/person_rules.dart and the
 * shell) and kept here, since texts and calls come with the app closed:
 *
 * * Do Not Disturb (this device): texts arrive with no notification, and
 *   incoming calls are declined (truly_dialer's PhoneInCallService).
 * * No Messages (Global): incoming texts are held on the phone ([HeldSms])
 *   until it ends, as the server holds Truly messages.
 * * No Calls (Global): incoming calls are declined.
 * * Not Receiving SMS Messages (Global) (this phone; the user asked,
 *   2026-10-15): incoming texts are held as for No Messages, and each
 *   number that writes gets one automatic reply asking them to call
 *   ([replyNoSms]; its words are the user's).
 * * Per person, by number: Throttle (texts a minute) and Unread messages
 *   allowed; texts beyond them are held until the minute allows or the
 *   conversation is read.
 */
object QuietRules {
    private const val PREFS = "quiet_rules"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * Saves what Dart says. Ends are milliseconds since 1970; 0 is "until
     * turned off". Limits: {number: {maxPerMinute, unreadLimit}}. Sounds:
     * {number: {sms?, call?}}, each a sound's uri or "none" (left out: the
     * phone's default), from the person's contact card (2026-10-15).
     */
    fun set(
        context: Context,
        doNotDisturb: Boolean?,
        noMessages: Boolean?,
        noMessagesUntil: Long?,
        noCalls: Boolean?,
        noCallsUntil: Long?,
        limits: Map<String, Map<String, Any?>>?,
        sounds: Map<String, Map<String, Any?>>? = null,
    ) {
        val edit = prefs(context).edit()
        doNotDisturb?.let { edit.putBoolean("dnd", it) }
        noMessages?.let { edit.putBoolean("noMessages", it) }
        noMessagesUntil?.let { edit.putLong("noMessagesUntil", it) }
        noCalls?.let { edit.putBoolean("noCalls", it) }
        noCallsUntil?.let { edit.putLong("noCallsUntil", it) }
        if (limits != null) {
            val json = JSONObject()
            for ((number, l) in limits) {
                // "*": the defaults for everyone (the Limits page, 2026-10-06).
                val k = if (number == DEFAULT) DEFAULT else key(number)
                if (k.isEmpty()) continue
                json.put(
                    k,
                    JSONObject().apply {
                        (l["maxPerMinute"] as? Number)?.let { put("maxPerMinute", it.toInt()) }
                        (l["unreadLimit"] as? Number)?.let { put("unreadLimit", it.toInt()) }
                        if (l["notifyThrottled"] == true) put("notifyThrottled", true)
                    },
                )
            }
            edit.putString("limits", json.toString())
        }
        if (sounds != null) {
            val json = JSONObject()
            for ((number, s) in sounds) {
                val k = key(number)
                if (k.isEmpty()) continue
                json.put(
                    k,
                    JSONObject().apply {
                        (s["sms"] as? String)?.takeIf { it.isNotEmpty() }?.let { put("sms", it) }
                        (s["call"] as? String)?.takeIf { it.isNotEmpty() }?.let { put("call", it) }
                    },
                )
            }
            edit.putString("sounds", json.toString())
        }
        edit.apply()
    }

    /**
     * The sound chosen for [address]'s texts ("sms") or phone calls
     * ("call"): a sound's uri, or "none" for Silenced; null for the phone's
     * default.
     */
    fun soundFor(context: Context, address: String?, kind: String): String? {
        if (address.isNullOrBlank()) return null
        val raw = prefs(context).getString("sounds", null) ?: return null
        return try {
            JSONObject(raw).optJSONObject(key(address))
                ?.optString(kind, "")
                ?.takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            null
        }
    }

    fun doNotDisturb(context: Context) = prefs(context).getBoolean("dnd", false)

    private fun activeUntil(on: Boolean, until: Long, now: Long) = on && (until <= 0 || now < until)

    /** Texts are held now: No Messages (Global), or Not Receiving SMS Messages. */
    fun messagesHeld(context: Context, now: Long = System.currentTimeMillis()): Boolean {
        val p = prefs(context)
        return activeUntil(p.getBoolean("noMessages", false), p.getLong("noMessagesUntil", 0), now) ||
            smsRefused(context, now)
    }

    /**
     * When the holding ends by itself; 0 for "when turned off". With both
     * on, the later end (either until turned off: 0).
     */
    fun messagesHeldUntil(context: Context, now: Long = System.currentTimeMillis()): Long {
        val p = prefs(context)
        val ends = mutableListOf<Long>()
        if (activeUntil(p.getBoolean("noMessages", false), p.getLong("noMessagesUntil", 0), now)) {
            ends += p.getLong("noMessagesUntil", 0)
        }
        if (smsRefused(context, now)) ends += p.getLong("noSmsUntil", 0)
        if (ends.isEmpty()) return p.getLong("noMessagesUntil", 0)
        return if (ends.any { it <= 0 }) 0 else ends.max()
    }

    // ----------------------------------- Not Receiving SMS Messages (Global)

    /** What the automatic reply says until the user writes their own. */
    const val NO_SMS_REPLY =
        "Automatic reply: I'm not receiving text messages right now. Please call me instead."

    /** Not Receiving SMS Messages (Global) is on now. */
    fun smsRefused(context: Context, now: Long = System.currentTimeMillis()): Boolean {
        val p = prefs(context)
        return activeUntil(p.getBoolean("noSms", false), p.getLong("noSmsUntil", 0), now)
    }

    /**
     * Turns it on (until [until], ms since 1970; 0 until turned off) or off,
     * with whether to reply and the reply's words (null: as they were).
     * Turned on afresh, everyone may be answered once again.
     */
    fun setNoSms(context: Context, on: Boolean, until: Long, reply: Boolean?, text: String?) {
        val p = prefs(context)
        val edit = p.edit().putBoolean("noSms", on).putLong("noSmsUntil", if (on) until else 0)
        if (on && !smsRefused(context)) {
            edit.putLong("noSmsSince", System.currentTimeMillis()).putString("noSmsReplied", "{}")
        }
        reply?.let { edit.putBoolean("noSmsReply", it) }
        text?.let { edit.putString("noSmsText", it) }
        edit.apply()
    }

    /** {on, until, reply, text, since} for Dart. */
    fun noSms(context: Context): Map<String, Any?> {
        val p = prefs(context)
        return mapOf(
            "on" to smsRefused(context),
            "until" to p.getLong("noSmsUntil", 0),
            "reply" to p.getBoolean("noSmsReply", true),
            "text" to (p.getString("noSmsText", null) ?: NO_SMS_REPLY),
        )
    }

    /**
     * One automatic reply to [address] while Not Receiving SMS Messages is
     * on (each number once each time it is turned on). Never to a short code
     * or a name (not a phone number), nor to an automatic reply.
     */
    fun replyNoSms(context: Context, address: String, body: String) {
        try {
            val p = prefs(context)
            if (!smsRefused(context) || !p.getBoolean("noSmsReply", true)) return
            if (body.trimStart().startsWith("Automatic reply", ignoreCase = true)) return
            val k = key(address)
            if (k.length < 7) return
            val replied = try { JSONObject(p.getString("noSmsReplied", "{}") ?: "{}") } catch (e: Exception) { JSONObject() }
            if (replied.has(k)) return
            // Written down before it goes: never twice, even after a crash.
            replied.put(k, System.currentTimeMillis())
            p.edit().putString("noSmsReplied", replied.toString()).apply()
            val words = p.getString("noSmsText", null)?.trim().orEmpty().ifEmpty { NO_SMS_REPLY }
            SmsStore.send(context, address, words)
        } catch (e: Exception) {
            // No signal or no permission: the text stays held all the same.
        }
    }

    /** An incoming call is turned down: Do Not Disturb, or No Calls (Global). */
    fun callsRefused(context: Context, now: Long = System.currentTimeMillis()): Boolean {
        val p = prefs(context)
        return doNotDisturb(context) ||
            activeUntil(p.getBoolean("noCalls", false), p.getLong("noCallsUntil", 0), now)
    }

    /** No notification for what arrives: Do Not Disturb, or No Messages. */
    fun silent(context: Context) = doNotDisturb(context) || messagesHeld(context)

    /** The key of the limits for everyone ("Limits" in the Phone and SMS places). */
    const val DEFAULT = "*"

    /**
     * Throttle and unread limit for [address]: (texts a minute, unread allowed);
     * null for none. Their own, else the default for everyone, each on its own.
     */
    fun limitsFor(context: Context, address: String): Pair<Int?, Int?> {
        val raw = prefs(context).getString("limits", null) ?: return Pair(null, null)
        return try {
            val all = JSONObject(raw)
            val own = all.optJSONObject(key(address))
            val everyone = all.optJSONObject(DEFAULT)
            fun pick(name: String): Int? = when {
                own != null && own.has(name) -> own.getInt(name)
                everyone != null && everyone.has(name) -> everyone.getInt(name)
                else -> null
            }
            Pair(pick("maxPerMinute"), pick("unreadLimit"))
        } catch (e: Exception) {
            Pair(null, null)
        }
    }

    // ------------------------------------------ throttle notices (the user
    // asked, 2026-10-05): someone throttled is told by a text, when the
    // Throttling dialog's "notify user when they are throttled" is on, at
    // most once in [NOTICE_EVERY_MS] (two auto-replying phones must not
    // loop), and never again once they reply STOP to one.

    /** The text someone throttled is sent. */
    const val THROTTLE_NOTICE =
        "Auto-reply: I am getting a lot of texts from you right now, so yours " +
            "will reach me a little later. Reply STOP to stop these notices."

    private const val NOTICE_EVERY_MS = 10 * 60 * 1000L

    private fun noticeFlag(context: Context, address: String): Boolean {
        val raw = prefs(context).getString("limits", null) ?: return false
        return try {
            val all = JSONObject(raw)
            all.optJSONObject(key(address))?.optBoolean("notifyThrottled", false) == true ||
                all.optJSONObject(DEFAULT)?.optBoolean("notifyThrottled", false) == true
        } catch (e: Exception) {
            false
        }
    }

    private fun stopped(context: Context): MutableSet<String> =
        prefs(context).getStringSet("throttleStopped", emptySet())!!.toMutableSet()

    private fun noticeTimes(context: Context): JSONObject = try {
        JSONObject(prefs(context).getString("throttleNoticed", null) ?: "{}")
    } catch (e: Exception) {
        JSONObject()
    }

    /**
     * One of [address]'s texts was just held by Throttle: tells them, when
     * their notice is on, they have not said STOP, and none went to them
     * in the last ten minutes. Never throws.
     */
    fun noticeThrottled(context: Context, address: String) {
        try {
            val k = key(address)
            if (k.isEmpty() || !noticeFlag(context, address) || k in stopped(context)) return
            val times = noticeTimes(context)
            val now = System.currentTimeMillis()
            if (now - times.optLong(k, 0) < NOTICE_EVERY_MS) return
            times.put(k, now)
            prefs(context).edit().putString("throttleNoticed", times.toString()).apply()
            SmsStore.send(context, address, THROTTLE_NOTICE)
        } catch (e: Exception) {
            // No signal or no permission: the text stays held all the same.
        }
    }

    /**
     * A text from [address]: "STOP" (any case, alone) from someone who was
     * sent a throttle notice ends their notices for good. The text itself
     * comes in as usual.
     */
    fun takeStop(context: Context, address: String, body: String) {
        if (!body.trim().equals("STOP", ignoreCase = true)) return
        val k = key(address)
        if (k.isEmpty() || !noticeTimes(context).has(k)) return
        val all = stopped(context)
        if (all.add(k)) prefs(context).edit().putStringSet("throttleStopped", all).apply()
    }

    /** A number as it is matched: its last ten digits, however it is written. */
    fun key(address: String): String = address.filter { it.isDigit() }.takeLast(10)
}

/**
 * Texts kept back by [QuietRules] (No Messages, Throttle, Unread messages
 * allowed), on the phone only, oldest first, and filed into the inbox, with
 * their own times, once they may be. Let out when No Messages ends or is
 * turned off, when a conversation is read, as the minute allows (an alarm),
 * as each new text arrives, or all at once ("Show now").
 */
object HeldSms {
    private const val PREFS = "held_sms"
    private const val ITEMS = "items"
    private const val WINDOW_MS = 60_000L

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    private fun items(context: Context): MutableList<JSONObject> {
        val raw = prefs(context).getString(ITEMS, "[]") ?: "[]"
        return try {
            val array = JSONArray(raw)
            MutableList(array.length()) { array.getJSONObject(it) }
        } catch (e: Exception) {
            mutableListOf()
        }
    }

    @Synchronized
    private fun save(context: Context, items: List<JSONObject>) {
        prefs(context).edit().putString(ITEMS, JSONArray(items).toString()).apply()
    }

    fun count(context: Context) = items(context).size

    /** Why a text from [address] arriving now is held, or null to file it. */
    fun reasonToHold(context: Context, address: String): String? {
        if (QuietRules.messagesHeld(context)) return "noMessages"
        // Block Incoming Text Messages on their contact card (ContactBans.kt).
        if (ContactBans.smsBanned(context, address)) return "banned"
        val k = QuietRules.key(address)
        // Theirs already waiting: this one waits behind them, in order.
        if (k.isNotEmpty() && items(context).any { QuietRules.key(it.optString("address")) == k }) {
            return "behind"
        }
        return overLimit(context, address)
    }

    /** "throttle" or "unread" when [address]'s limits say another may not be filed now. */
    private fun overLimit(context: Context, address: String): String? {
        val (perMinute, unreadLimit) = QuietRules.limitsFor(context, address)
        if (perMinute == null && unreadLimit == null) return null
        val thread = try {
            SmsStore.threadFor(context, listOf(address))
        } catch (e: Exception) {
            return null
        }
        val resolver = context.contentResolver
        if (perMinute != null) {
            val since = System.currentTimeMillis() - WINDOW_MS
            val recent = resolver.query(
                Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms._ID),
                "${Telephony.Sms.THREAD_ID} = ? AND ${Telephony.Sms.TYPE} = ? AND ${Telephony.Sms.DATE} > ?",
                arrayOf(thread.toString(), Telephony.Sms.MESSAGE_TYPE_INBOX.toString(), since.toString()),
                null,
            )?.use { it.count } ?: 0
            if (recent >= perMinute) return "throttle"
        }
        if (unreadLimit != null) {
            val unread = resolver.query(
                Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms._ID),
                "${Telephony.Sms.THREAD_ID} = ? AND ${Telephony.Sms.TYPE} = ? AND ${Telephony.Sms.READ} = 0",
                arrayOf(thread.toString(), Telephony.Sms.MESSAGE_TYPE_INBOX.toString()),
                null,
            )?.use { it.count } ?: 0
            if (unread >= unreadLimit) return "unread"
        }
        return null
    }

    fun hold(context: Context, address: String, body: String, date: Long, dateSent: Long, subscription: Int, reason: String) {
        val all = items(context)
        all.add(
            JSONObject().apply {
                put("address", address)
                put("body", body)
                put("date", date)
                put("dateSent", dateSent)
                put("sub", subscription)
                put("reason", reason)
            },
        )
        save(context, all)
        scheduleCheck(context)
    }

    /**
     * Files every held text that may go now ([all]: every one), oldest
     * first, and says so in a notification per conversation (none under Do
     * Not Disturb). Answers how many were let out.
     */
    @Synchronized
    fun release(context: Context, all: Boolean = false): Int {
        // Texts are read and written only as the default SMS app (Google
        // Play, 2026-10-29).
        if (!SmsStore.isDefault(context)) return 0
        val held = items(context)
        if (held.isEmpty()) return 0
        if (!all && QuietRules.messagesHeld(context)) {
            scheduleCheck(context)
            return 0
        }
        val kept = mutableListOf<JSONObject>()
        val blocked = mutableSetOf<String>()
        val newest = LinkedHashMap<Long, Pair<String, String>>()
        for (item in held) {
            val address = item.optString("address")
            val k = QuietRules.key(address)
            // One of theirs still waits: the rest of theirs wait behind it.
            if (!all && (k in blocked || ContactBans.smsBanned(context, address) || overLimit(context, address) != null)) {
                blocked.add(k)
                kept.add(item)
                continue
            }
            val row = context.contentResolver.insert(
                Telephony.Sms.Inbox.CONTENT_URI,
                ContentValues().apply {
                    put(Telephony.Sms.ADDRESS, address)
                    put(Telephony.Sms.BODY, item.optString("body"))
                    put(Telephony.Sms.DATE, item.optLong("date"))
                    put(Telephony.Sms.DATE_SENT, item.optLong("dateSent"))
                    put(Telephony.Sms.READ, 0)
                    put(Telephony.Sms.SEEN, 0)
                    val sub = item.optInt("sub", SubscriptionManager.INVALID_SUBSCRIPTION_ID)
                    if (sub != SubscriptionManager.INVALID_SUBSCRIPTION_ID) put(Telephony.Sms.SUBSCRIPTION_ID, sub)
                },
            )
            val thread = row?.let { threadOf(context, it) } ?: SmsStore.threadFor(context, listOf(address))
            newest[thread] = Pair(address, item.optString("body"))
        }
        save(context, kept)
        for ((thread, text) in newest) {
            SmsStore.notifyArrived(context, thread, listOf(text.first), text.first, text.second)
        }
        if (newest.isNotEmpty()) SmsStore.changed(context, mapOf("kind" to "changed"))
        if (kept.isNotEmpty()) scheduleCheck(context)
        return held.size - kept.size
    }

    private fun threadOf(context: Context, row: Uri): Long? =
        context.contentResolver.query(row, arrayOf(Telephony.Sms.THREAD_ID), null, null, null)
            ?.use { if (it.moveToFirst()) it.getLong(0) else null }

    /**
     * Looks again when held texts may go: at No Messages' end, or in a
     * minute for Throttle (inexact: Android may run it a little later).
     */
    private fun scheduleCheck(context: Context) {
        val now = System.currentTimeMillis()
        val until = QuietRules.messagesHeldUntil(context)
        val at = if (QuietRules.messagesHeld(context, now)) {
            if (until <= 0) return // Until turned off: Dart says when.
            until + 1_000
        } else {
            now + WINDOW_MS
        }
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending(context, HeldSmsReceiver::class.java))
    }

    fun pending(context: Context, receiver: Class<*>): PendingIntent = PendingIntent.getBroadcast(
        context,
        0,
        Intent(context, receiver),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}

/** The alarm that lets held texts out when they may go ([HeldSms]). */
class HeldSmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val result = goAsync()
        Thread {
            try {
                HeldSms.release(context)
                ContactBans.checkEnded(context)
            } catch (e: Exception) {
                // Tried again with the next text, read or app start.
            } finally {
                result.finish()
            }
        }.start()
    }
}

/**
 * Texts written under a person's Auto delay, kept on the phone and sent
 * when their time comes ([ScheduledSmsReceiver], an inexact alarm: Android
 * may send it a little later). Each can be cancelled until then.
 */
object ScheduledSms {
    private const val PREFS = "scheduled_sms"
    private const val ITEMS = "items"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    private fun items(context: Context): MutableList<JSONObject> {
        val raw = prefs(context).getString(ITEMS, "[]") ?: "[]"
        return try {
            val array = JSONArray(raw)
            MutableList(array.length()) { array.getJSONObject(it) }
        } catch (e: Exception) {
            mutableListOf()
        }
    }

    @Synchronized
    private fun save(context: Context, items: List<JSONObject>) {
        prefs(context).edit().putString(ITEMS, JSONArray(items).toString()).apply()
    }

    /** Keeps [body] for [address], to go at [at]; answers its id. */
    fun add(context: Context, address: String, body: String, at: Long): String {
        val id = "s${System.currentTimeMillis()}${(0..999).random()}"
        val all = items(context)
        all.add(
            JSONObject().apply {
                put("id", id)
                put("address", address)
                put("body", body)
                put("at", at)
            },
        )
        save(context, all)
        schedule(context)
        return id
    }

    /** Those waiting for [address] (any number written the same), soonest first. */
    fun forAddress(context: Context, address: String): List<Map<String, Any?>> {
        val k = QuietRules.key(address)
        return items(context)
            .filter { QuietRules.key(it.optString("address")) == k }
            .sortedBy { it.optLong("at") }
            .map {
                mapOf(
                    "id" to it.optString("id"),
                    "address" to it.optString("address"),
                    "body" to it.optString("body"),
                    "at" to it.optLong("at"),
                )
            }
    }

    fun cancel(context: Context, id: String): Boolean {
        val all = items(context)
        val removed = all.removeAll { it.optString("id") == id }
        if (removed) save(context, all)
        schedule(context)
        return removed
    }

    /** Sends every one whose time has come. */
    @Synchronized
    fun sendDue(context: Context) {
        val now = System.currentTimeMillis()
        val all = items(context)
        val due = all.filter { it.optLong("at") <= now }
        if (due.isEmpty()) {
            schedule(context)
            return
        }
        save(context, all - due.toSet())
        for (item in due) {
            try {
                SmsStore.send(context, item.optString("address"), item.optString("body"))
            } catch (e: Exception) {
                // No signal or no permission: SmsStore files it as failed where it can.
            }
        }
        schedule(context)
    }

    /** The alarm for the next one due, or none. */
    private fun schedule(context: Context) {
        val next = items(context).minOfOrNull { it.optLong("at") }
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        val pending = HeldSms.pending(context, ScheduledSmsReceiver::class.java)
        if (next == null) {
            alarms.cancel(pending)
            return
        }
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pending)
    }
}

/** Sends the texts whose Auto delay is over ([ScheduledSms]). */
class ScheduledSmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val result = goAsync()
        Thread {
            try {
                ScheduledSms.sendDue(context)
            } catch (e: Exception) {
                // Tried again at the next app start.
            } finally {
                result.finish()
            }
        }.start()
    }
}
