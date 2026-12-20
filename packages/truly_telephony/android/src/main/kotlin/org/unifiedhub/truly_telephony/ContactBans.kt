package org.unifiedhub.truly_telephony

import android.app.AlarmManager
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

/**
 * Bans on one contact (the user asked, 2026-10-16, on any contact's card,
 * under Notifications): Ban Phone Calls and Block Incoming Text Messages,
 * each on or off with an end (hours or days; 0 is until turned off), each
 * with an automatic reply the user words.
 *
 * - A banned caller is turned away before the phone rings, and may be
 *   texted the call reply (once in six hours).
 * - A banned sender's texts are held on the phone (HeldSms, reason
 *   "banned") and come in when the ban ends; each text is answered after a
 *   delay (15 minutes at first) by the text reply, once while one is waiting.
 * - A reply of the notify words ("NOTIFY ME") asks to be told when the ban
 *   ends: they are texted then. Optionally another word lifts the ban at
 *   once (the user's choice; off at first).
 *
 * Replies may use <DATE AND TIME> (when their text came, or the call),
 * <DISPLAY NAME> (the user's own) and <END> (when the ban ends).
 */
object ContactBans {
    private const val PREFS = "contact_bans"

    const val CALL_TEXT =
        "Calls from your phone number have been temporarily disabled. If you would like a text when this is lifted, please reply: NOTIFY ME"
    const val SMS_TEXT =
        "This is an automated reply to your text message received at <DATE AND TIME>. Texts from your phone number have been temporarily blocked. If you would like a text when this is lifted, please reply: NOTIFY ME"
    const val NOTIFY_ACK = "Thank you. You will get a text when this is lifted. (Automatic reply)"
    const val LIFTED_TEXT = "The temporary block has been lifted. - <DISPLAY NAME> (Automatic reply)"
    const val DEFAULT_NOTIFY_WORD = "NOTIFY ME"
    private const val CALL_REPLY_EVERY_MS = 6 * 60 * 60 * 1000L

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun bans(context: Context): JSONObject = try {
        JSONObject(prefs(context).getString("bans", "{}") ?: "{}")
    } catch (e: Exception) {
        JSONObject()
    }

    private fun me(context: Context) = prefs(context).getString("me", "") ?: ""

    private fun active(on: Boolean, until: Long, now: Long) = on && (until <= 0 || now < until)

    private fun ban(context: Context, address: String): JSONObject? {
        val k = QuietRules.key(address)
        return if (k.length < 7) null else bans(context).optJSONObject(k)
    }

    fun callBanned(context: Context, address: String?, now: Long = System.currentTimeMillis()): Boolean {
        val b = address?.let { ban(context, it) } ?: return false
        return active(b.optBoolean("callsOn"), b.optLong("callsUntil"), now)
    }

    fun smsBanned(context: Context, address: String?, now: Long = System.currentTimeMillis()): Boolean {
        val b = address?.let { ban(context, it) } ?: return false
        return active(b.optBoolean("smsOn"), b.optLong("smsUntil"), now)
    }

    /**
     * Saves what Dart says: for each number key, {name, callsOn, callsUntil,
     * callsReply, callsText, smsOn, smsUntil, smsReply, smsDelayMin, smsText,
     * notifyWord, unblockWord}. What was waiting to be told of an end goes
     * out for any ban now over.
     */
    fun set(context: Context, all: Map<String, Map<String, Any?>>, ownName: String?) {
        val json = JSONObject()
        for ((number, m) in all) {
            val k = QuietRules.key(number)
            if (k.length < 7) continue
            val o = JSONObject()
            for ((name, value) in m) if (value != null) o.put(name, value)
            json.put(k, o)
        }
        prefs(context).edit().putString("bans", json.toString()).putString("me", ownName ?: "").apply()
        scheduleEnds(context)
        checkEnded(context)
    }

    /** {number key: {callsOn, smsOn}} as they stand now, for Dart to show. */
    fun state(context: Context): Map<String, Any?> {
        val now = System.currentTimeMillis()
        val out = mutableMapOf<String, Any?>()
        val b = bans(context)
        for (k in b.keys()) {
            val o = b.getJSONObject(k)
            out[k] = mapOf(
                "callsOn" to active(o.optBoolean("callsOn"), o.optLong("callsUntil"), now),
                "smsOn" to active(o.optBoolean("smsOn"), o.optLong("smsUntil"), now),
            )
        }
        return out
    }

    private fun fill(context: Context, text: String, at: Long, until: Long): String {
        val df = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        return text
            .replace("<DATE AND TIME>", df.format(Date(at)))
            .replace("<DISPLAY NAME>", me(context))
            .replace("<END>", if (until > 0) df.format(Date(until)) else "further notice")
    }

    /** A banned call was turned away: text them the call reply, at most every six hours. */
    fun replyCall(context: Context, address: String) {
        try {
            val b = ban(context, address) ?: return
            if (!b.optBoolean("callsReply", false)) return
            val k = QuietRules.key(address)
            val sent = prefs(context).getJSONObjectOrEmpty("callReplied")
            val now = System.currentTimeMillis()
            if (now - sent.optLong(k, 0) < CALL_REPLY_EVERY_MS) return
            sent.put(k, now)
            prefs(context).edit().putString("callReplied", sent.toString()).apply()
            val words = b.optString("callsText").trim().ifEmpty { CALL_TEXT }
            // Through our texting app when this one is not it (the Phone):
            // SmsStore.send alone sent nothing there (2026-12-18).
            ReplyTexts.send(context, address, fill(context, words, now, b.optLong("callsUntil")), "call ban reply")
        } catch (e: Exception) {
            // No signal or no permission: the call was turned away all the same.
        }
    }

    private fun android.content.SharedPreferences.getJSONObjectOrEmpty(name: String): JSONObject = try {
        JSONObject(getString(name, "{}") ?: "{}")
    } catch (e: Exception) {
        JSONObject()
    }

    /**
     * A text from [address] arrived: the notify and unblock words are
     * acted on, and, while its texts are blocked, a reply is set to go
     * after the delay (one at a time).
     */
    fun onIncoming(context: Context, address: String, body: String) {
        try {
            val b = ban(context, address) ?: return
            val k = QuietRules.key(address)
            val now = System.currentTimeMillis()
            val smsOn = active(b.optBoolean("smsOn"), b.optLong("smsUntil"), now)
            val callsOn = active(b.optBoolean("callsOn"), b.optLong("callsUntil"), now)
            if (!smsOn && !callsOn) return
            // An automatic reply is never answered (two phones would loop).
            val said = body.trim().uppercase()
            if (said.contains("(AUTOMATIC REPLY)") || said.startsWith("THIS IS AN AUTOMATED REPLY")) return
            val unblock = b.optString("unblockWord").trim().uppercase()
            if (unblock.isNotEmpty() && said.contains(unblock)) {
                lift(context, k)
                return
            }
            val notify = b.optString("notifyWord", DEFAULT_NOTIFY_WORD).trim().uppercase()
            if (notify.isNotEmpty() && said.contains(notify)) {
                val list = prefs(context).getJSONObjectOrEmpty("notify")
                if (!list.has(k)) {
                    list.put(k, address)
                    prefs(context).edit().putString("notify", list.toString()).apply()
                    SmsStore.send(context, address, NOTIFY_ACK)
                }
                return
            }
            if (smsOn && b.optBoolean("smsReply", false)) scheduleReply(context, b, k, address, now)
        } catch (e: Exception) {
            // The text is held all the same.
        }
    }

    private fun scheduleReply(context: Context, b: JSONObject, k: String, address: String, now: Long) {
        val pending = prefs(context).getJSONObjectOrEmpty("pendingReply")
        // One waiting: this text is answered by it.
        if (pending.optLong(k, 0) > now) return
        val delay = b.optInt("smsDelayMin", 15).coerceIn(0, 7 * 24 * 60) * 60_000L
        val words = b.optString("smsText").trim().ifEmpty { SMS_TEXT }
        val at = now + delay
        ScheduledSms.add(context, address, fill(context, words, now, b.optLong("smsUntil")), at)
        pending.put(k, at)
        prefs(context).edit().putString("pendingReply", pending.toString()).apply()
    }

    /** Lifts [k]'s bans now; anyone who asked is told. */
    fun lift(context: Context, k: String) {
        val all = bans(context)
        val o = all.optJSONObject(k) ?: return
        o.put("callsOn", false)
        o.put("smsOn", false)
        prefs(context).edit().putString("bans", all.toString()).apply()
        try {
            HeldSms.release(context)
        } catch (e: Exception) {
        }
        checkEnded(context)
    }

    /**
     * For every number whose bans are all over, those who asked ("NOTIFY
     * ME") are texted that it is lifted. Run when the settings change, at a
     * ban's end (an alarm) and as texts are let out.
     */
    fun checkEnded(context: Context) {
        val notify = prefs(context).getJSONObjectOrEmpty("notify")
        if (notify.length() == 0) return
        val all = bans(context)
        val now = System.currentTimeMillis()
        val done = mutableListOf<String>()
        for (k in notify.keys()) {
            val o = all.optJSONObject(k)
            val still = o != null &&
                (active(o.optBoolean("callsOn"), o.optLong("callsUntil"), now) ||
                    active(o.optBoolean("smsOn"), o.optLong("smsUntil"), now))
            if (still) continue
            try {
                ReplyTexts.send(context, notify.getString(k), fill(context, LIFTED_TEXT, now, 0), "ban lifted")
            } catch (e: Exception) {
            }
            done.add(k)
        }
        if (done.isEmpty()) return
        for (k in done) notify.remove(k)
        prefs(context).edit().putString("notify", notify.toString()).apply()
    }

    /** An alarm at each ban's end, to let its held texts in and tell those waiting. */
    private fun scheduleEnds(context: Context) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        val all = bans(context)
        for (k in all.keys()) {
            val o = all.getJSONObject(k)
            for (name in listOf("callsUntil", "smsUntil")) {
                val until = o.optLong(name)
                if (until > System.currentTimeMillis()) {
                    alarms.setAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP,
                        until + 1_000,
                        android.app.PendingIntent.getBroadcast(
                            context,
                            ("$k$name").hashCode(),
                            android.content.Intent(context, HeldSmsReceiver::class.java),
                            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
                        ),
                    )
                }
            }
        }
    }
}
