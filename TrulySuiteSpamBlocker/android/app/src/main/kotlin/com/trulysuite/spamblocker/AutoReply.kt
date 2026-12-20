package com.trulysuite.spamblocker

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.ContactsContract
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import org.unifiedhub.truly_sms_request.TrulySmsRequest
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Voicemail auto-reply, the phone's side (the user asked, 2026-10-21): what
 * happens when a call is missed, whether or not the app is open.
 *
 * Told of a missed call by [MissedCallReceiver] (Truly Suite Phone, on the
 * phone itself), [MissedCalls] (a screened call that rang and was never
 * answered, from the phone's call state; since 2026-11-16 in place of
 * reading the phone app's notifications) or [StraightToVoicemail] (a call
 * screened away), it:
 *
 * 1. keeps the call in a short on-phone record (the last 24 hours), which
 *    the voicemail list checks a caller's typed number against ("Called you
 *    2 minutes ago" / "Unverified number");
 * 2. when the user turned auto-reply on (Settings, after being told plainly
 *    what it does), asks trulysuite.com for a pair of voicemail links for
 *    the caller (POST /api/voicemail/pairs), keeps the phone's half for the
 *    app to collect ([takePending]), and gets the caller's link to them
 *    (the user asked, 2026-11-16, when this app stopped being a texting
 *    app):
 *    - **Sent automatically by Truly Suite SMS** while it is the phone's
 *      default SMS app: asked through truly_sms_request's TrulySmsRequest,
 *      a broadcast only apps signed with our key may send
 *      (com.trulysuite.permission.SEND_AUTO_REPLY), the whole text with
 *      the link in it handed over, so Truly Suite SMS needs no internet.
 *      It shows it in the conversation, in a notification and in a bar.
 *    - **You tap Send in your texting app** otherwise (Truly Suite SMS not
 *      installed, or not the default): a notification "Send <them> your
 *      voicemail link?" whose tap opens the default SMS app on them
 *      (ACTION_SENDTO smsto: with sms_body), the text written in. This
 *      app holds no SMS permission.
 *    Either way: one text per caller per 30 minutes, never to a call a
 *    spam rule matched.
 *
 * The app's Dart side tells it the settings ([configure]).
 */
object AutoReply {
    private const val TAG = "AutoReply"
    private const val PREFS = "voicemail_auto_reply"
    private const val CALLS = "calls"
    private const val PENDING = "pending"
    private const val SENT = "sent"

    /** Truly Suite SMS, our texting app (Settings recommends it). */
    const val SMS_APP = "com.trulysuite.sms"
    const val PHONE = "com.trulysuite.phone"

    /** Said with the text by the app that sends it. */
    private const val FROM_APP = "Spam Shield and Voicemail"
    private const val REASON = "missed call voicemail link"

    private const val CHANNEL = "voicemail_auto_reply"
    private const val KEEP_MS = 24L * 60 * 60 * 1000
    private const val SAME_CALL_MS = 3L * 60 * 1000
    private const val ONE_TEXT_PER_MS = 30L * 60 * 1000

    private val work = Executors.newSingleThreadExecutor()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ------------------------------------------------------------ settings

    /** The settings from Dart: [settings] as the app keeps them. */
    fun configure(context: Context, settings: Map<*, *>) {
        prefs(context).edit().apply {
            putBoolean("enabled", settings["enabled"] == true)
            putString("message", settings["message"] as? String ?: "")
            putString("server", settings["server"] as? String ?: "https://trulysuite.com")
            // Go straight to voicemail, each rule by itself (the user asked,
            // 2026-10-23: any together, in place of one choice of four).
            putBoolean("straightAll", settings["straightAll"] == true)
            putBoolean("straightPrivate", settings["straightPrivate"] == true)
            putBoolean("straightNotInContacts", settings["straightNotInContacts"] == true)
            putBoolean("straightPeople", settings["straightPeople"] == true)
            remove("straightMode")
            putString("straightNumbers", JSONArray((settings["straightNumbers"] as? List<*>).orEmpty()).toString())
            // On the phone (the user asked, 2026-11-26).
            putBoolean("busyOn", settings["busyOn"] == true)
            putString("busyMessage", settings["busyMessage"] as? String ?: "")
        }.apply()
    }

    // ----------------------------------------------------------- on the phone

    /**
     * "On the phone" (the user asked, 2026-11-26: like straight to
     * voicemail, "but instead it sends a text"): while it is on, a call
     * (not spam, with a number) is turned away without ringing and the
     * caller is texted [BUSY_TEXT] (or the user's own words), asking
     * whether a call back in ten to fifteen minutes suits them. Truly
     * Suite SMS reads their answer and sets a call-back reminder
     * (truly_telephony CallbackOffers, which knows the text by [BUSY_REASON]).
     */
    fun busyOn(context: Context) = prefs(context).getBoolean("busyOn", false)

    const val BUSY_TEXT = "I am currently on the phone, I should be available in ten to fifteen " +
        "minutes, would that be a good time to call back? Please reply yes if so, and if not " +
        "just text me the time you would like to receive a call back."

    /** truly_telephony CallbackOffers.REASON: how Truly Suite SMS knows to read the answer. */
    private const val BUSY_REASON = "on the phone, call back offer"

    /**
     * A call turned away by "On the phone": kept as a missed call already
     * replied to (no voicemail link as well), and the caller texted, once
     * per caller per 30 minutes.
     */
    fun busy(context: Context, number: String, name: String?, at: Long) {
        val app = context.applicationContext
        work.execute {
            try {
                if (!remember(app, number, name, at, "on the phone", missed = true, spam = false)) return@execute
                val p = prefs(app)
                val key = digits(number)
                val sent = JSONObject(p.getString(SENT, "{}") ?: "{}")
                if (System.currentTimeMillis() - sent.optLong("busy:$key") < ONE_TEXT_PER_MS) return@execute
                sent.put("busy:$key", System.currentTimeMillis())
                p.edit().putString(SENT, sent.toString()).apply()
                val text = p.getString("busyMessage", "").orEmpty().ifBlank { BUSY_TEXT }
                val ours = TrulySmsRequest.oursIfDefault(app)
                if (ours != null) {
                    TrulySmsRequest.askOurs(app, ours, number, text, FROM_APP, BUSY_REASON) { code ->
                        if (code != TrulySmsRequest.RESULT_SENT) offerToSend(app, number, name, text, busy = true)
                    }
                } else {
                    offerToSend(app, number, name, text, busy = true)
                }
            } catch (e: Exception) {
                Log.w(TAG, "busy: $e")
            }
        }
    }

    /** Go straight to voicemail's rules, each on or off. */
    data class StraightRules(
        val all: Boolean,
        val withheld: Boolean,
        val notInContacts: Boolean,
        val people: Boolean,
    )

    fun straightRules(context: Context): StraightRules {
        val p = prefs(context)
        // The one choice of before, until the app tells the rules.
        return when (p.getString("straightMode", null)) {
            "all" -> StraightRules(all = true, withheld = false, notInContacts = false, people = false)
            "unknown" -> StraightRules(all = false, withheld = false, notInContacts = true, people = false)
            "chosen" -> StraightRules(all = false, withheld = false, notInContacts = false, people = true)
            else -> StraightRules(
                all = p.getBoolean("straightAll", false),
                withheld = p.getBoolean("straightPrivate", false),
                notInContacts = p.getBoolean("straightNotInContacts", false),
                people = p.getBoolean("straightPeople", false),
            )
        }
    }

    fun enabled(context: Context) = prefs(context).getBoolean("enabled", false)


    fun straightNumbers(context: Context): Set<String> {
        val list = JSONArray(prefs(context).getString("straightNumbers", "[]") ?: "[]")
        return (0 until list.length()).map { digits(list.optString(it)) }.filter { it.isNotEmpty() }.toSet()
    }

    // ---------------------------------------------------------------- calls

    /** The last ten digits, for matching one way of writing a number to another. */
    fun digits(number: String): String = number.filter { it.isDigit() }.takeLast(10)

    /**
     * A call from [number] (or only [name], when the notification gave no
     * number) seen at [at]: kept, and replied to when it was [missed] and
     * auto-reply is on, unless it was [spam] (a spam rule matched: texting
     * would tell a spammer the number is live). Several notices of one call
     * (a notification updated, a screened call then its missed-call notice)
     * count once, and the spam mark stays with the call.
     */
    fun called(
        context: Context,
        number: String?,
        name: String?,
        at: Long,
        missed: Boolean,
        source: String,
        spam: Boolean = false,
        done: (() -> Unit)? = null,
    ) {
        val app = context.applicationContext
        work.execute {
            try {
                val resolved = number?.takeIf { digits(it).length >= 7 } ?: name?.let { numberFor(app, it) }
                val due = remember(app, resolved, name, at, source, missed, spam)
                if (due && resolved != null && enabled(app)) reply(app, resolved, name, at)
            } catch (e: Exception) {
                Log.w(TAG, "call: $e")
            } finally {
                done?.invoke()
            }
        }
    }

    /**
     * "Truly Voicemail" tapped on a ringing call in Truly Suite Phone (the
     * user asked, 2026-10-25): the caller's link made and texted now,
     * whether or not auto-reply is on and however lately they were texted
     * one. The call is kept as replied to, so its missed-call notice, if
     * any, sends no second one.
     */
    fun sendLinkNow(context: Context, number: String, at: Long, done: (() -> Unit)? = null) {
        val app = context.applicationContext
        work.execute {
            try {
                if (digits(number).length >= 7) {
                    remember(app, number, null, at, "phone", missed = true, spam = false)
                    reply(app, number, null, at, force = true)
                }
            } catch (e: Exception) {
                Log.w(TAG, "link now: $e")
            } finally {
                done?.invoke()
            }
        }
    }

    /**
     * Kept in the record; true when it is now a missed call to reply to:
     * [missed], not spam (now or as first seen), and not already replied to.
     * (A call screened and let ring, then missed, is replied to at its
     * missed-call notice.)
     */
    @Synchronized
    private fun remember(
        context: Context,
        number: String?,
        name: String?,
        at: Long,
        source: String,
        missed: Boolean,
        spam: Boolean,
    ): Boolean {
        val p = prefs(context)
        val now = System.currentTimeMillis()
        val old = JSONArray(p.getString(CALLS, "[]") ?: "[]")
        val kept = JSONArray()
        var seen: JSONObject? = null
        val key = number?.let { digits(it) }.orEmpty()
        for (i in 0 until old.length()) {
            val call = old.optJSONObject(i) ?: continue
            if (now - call.optLong("at") > KEEP_MS) continue
            val same = if (key.isNotEmpty()) {
                digits(call.optString("number")) == key
            } else {
                call.optString("number").isEmpty() && call.optString("name") == (name ?: "")
            }
            if (same && seen == null && Math.abs(call.optLong("at") - at) < SAME_CALL_MS) seen = call
            kept.put(call)
        }
        val due: Boolean
        val call = seen
        if (call != null) {
            val wasSpam = call.optBoolean("spam")
            due = missed && !spam && !wasSpam && !call.optBoolean("replied")
            if (spam) call.put("spam", true)
            if (due) call.put("replied", true)
            if (call.optString("name").isEmpty() && !name.isNullOrBlank()) call.put("name", name)
        } else {
            due = missed && !spam
            kept.put(JSONObject().apply {
                put("number", number ?: "")
                put("name", name ?: "")
                put("at", at)
                put("source", source)
                put("spam", spam)
                put("replied", due)
            })
        }
        // The newest 200.
        val trimmed = if (kept.length() > 200) {
            JSONArray().also { t -> for (i in kept.length() - 200 until kept.length()) t.put(kept.get(i)) }
        } else {
            kept
        }
        p.edit().putString(CALLS, trimmed.toString()).apply()
        return due
    }

    /** The calls kept (the last 24 hours), for the voicemail list. */
    fun recentCalls(context: Context): List<Map<String, Any>> {
        val list = JSONArray(prefs(context).getString(CALLS, "[]") ?: "[]")
        val now = System.currentTimeMillis()
        return (0 until list.length()).mapNotNull { list.optJSONObject(it) }
            .filter { now - it.optLong("at") <= KEEP_MS }
            .map {
                mapOf(
                    "number" to it.optString("number"),
                    "name" to it.optString("name"),
                    "at" to it.optLong("at"),
                    "source" to it.optString("source"),
                    "spam" to it.optBoolean("spam"),
                )
            }
    }

    // ---------------------------------------------------------------- reply

    private fun reply(context: Context, number: String, name: String?, at: Long, force: Boolean = false) {
        val p = prefs(context)
        val key = digits(number)
        val sent = JSONObject(p.getString(SENT, "{}") ?: "{}")
        val now = System.currentTimeMillis()
        if (!force && now - sent.optLong(key) < ONE_TEXT_PER_MS) return
        val pair = try {
            makePair(context, number)
        } catch (e: Exception) {
            Log.w(TAG, "pair for $number: $e")
            return
        }
        sent.put(key, now)
        p.edit().putString(SENT, sent.toString()).apply()
        val ours = TrulySmsRequest.oursIfDefault(context)
        keepPending(context, number, pair, at, texted = ours != null)
        val text = message(context, pair.getString("callerUrl"))
        if (ours != null) {
            sendThroughOurs(context, ours, number, name, text)
        } else {
            offerToSend(context, number, name, text)
        }
    }

    /** What the caller is texted: the app's words, with their link in. */
    private fun message(context: Context, url: String): String {
        val template = prefs(context).getString("message", "").orEmpty()
        return if (template.contains("{url}")) {
            template.replace("{url}", url)
        } else {
            "Sorry I missed your call. Leave me a voicemail (up to 1 minute) here: $url"
        }
    }

    private fun makePair(context: Context, number: String): JSONObject {
        val server = prefs(context).getString("server", "https://trulysuite.com")!!.trimEnd('/')
        val connection = URL("$server/api/voicemail/pairs").openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 15000
            connection.readTimeout = 15000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Accept", "application/json")
            connection.outputStream.use { it.write(JSONObject().put("number", number).toString().toByteArray()) }
            val code = connection.responseCode
            val body = (if (code in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw IllegalStateException("server answered $code: $body")
            return JSONObject(body)
        } finally {
            connection.disconnect()
        }
    }

    /**
     * The phone's half of a pair, kept for the app (VoiceMailLinks.adopt),
     * with when the call was [at] and when the caller's link stops taking a
     * message, for the "Waiting for" card (the user asked, 2026-10-24);
     * [texted] when our SMS app sends it now (else the user taps Send).
     */
    @Synchronized
    private fun keepPending(context: Context, number: String, pair: JSONObject, at: Long, texted: Boolean) {
        val p = prefs(context)
        val list = JSONArray(p.getString(PENDING, "[]") ?: "[]")
        list.put(JSONObject().apply {
            put("number", number)
            put("callerUrl", pair.optString("callerUrl"))
            put("pickupUrl", pair.optString("pickupUrl"))
            put("pickupToken", pair.optString("pickupToken"))
            put("createdAt", java.time.Instant.now().toString())
            put("expiresAt", pair.optString("expiresAt"))
            if (pair.optString("callerExpiresAt").isNotEmpty()) put("callerExpiresAt", pair.optString("callerExpiresAt"))
            if (at > 0) put("calledAt", java.time.Instant.ofEpochMilli(at).toString())
            if (texted) put("textedAt", java.time.Instant.now().toString())
        })
        p.edit().putString(PENDING, list.toString()).apply()
    }

    /** The pairs asked for here since the app last took them, given once. */
    @Synchronized
    fun takePending(context: Context): String {
        val p = prefs(context)
        val list = p.getString(PENDING, "[]") ?: "[]"
        p.edit().putString(PENDING, "[]").apply()
        return list
    }

    // ---------------------------------------------------------------- texts

    fun defaultSms(context: Context): String? = TrulySmsRequest.defaultSms(context)

    /**
     * Asks [app], our default SMS app (Truly Suite SMS), to text the caller:
     * it shows the text in the conversation, in a notification and in a bar
     * in every Truly app, so nothing more is said here.
     */
    private fun sendThroughOurs(context: Context, app: String, number: String, name: String?, text: String) {
        TrulySmsRequest.askOurs(context, app, number, text, FROM_APP, REASON) { code ->
            if (code != TrulySmsRequest.RESULT_SENT) {
                // It could not (no longer the SMS app, a bad request): the
                // user sends it instead.
                offerToSend(context, number, name, text)
            }
        }
        Log.i(TAG, "asked $app to text $number")
    }

    private fun channel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Voicemail auto-reply", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Missed callers' voicemail links: sent, or ready for you to send"
            },
        )
    }

    private fun canNotify(context: Context) =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    private fun who(number: String, name: String?) = if (name.isNullOrBlank()) number else name

    /**
     * "Missed call from Jen: send voicemail link?": a tap opens the phone's
     * SMS app on the caller with the text written in; the user taps Send.
     */
    private fun offerToSend(context: Context, number: String, name: String?, text: String, busy: Boolean = false) {
        if (!canNotify(context)) return
        channel(context)
        val compose = TrulySmsRequest.composeIntent(context, number, text)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val id = digits(number).hashCode()
        val tap = PendingIntent.getActivity(
            context, id, compose, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val who = who(number, name)
        val notice = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Missed call from $who")
            .setContentText(if (busy) "Text $who you're on the phone?" else "Send $who your voicemail link?")
            .setStyle(
                NotificationCompat.BigTextStyle().bigText(
                    if (busy) "Tap to text them:\n$text" else "Tap to text them a link to leave you a voicemail:\n$text",
                ),
            )
            .setContentIntent(tap)
            .addAction(0, if (busy) "Send text" else "Send voicemail link", tap)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(id, notice)
        } catch (e: SecurityException) {
            Log.w(TAG, "notify: $e")
        }
    }

    // ------------------------------------------------------------- contacts

    private fun canReadContacts(context: Context) =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * The number of the contact called [name], when Contacts has exactly
     * one (a missed-call notice often names the caller, not their number).
     */
    fun numberFor(context: Context, name: String): String? {
        if (!canReadContacts(context) || name.isBlank()) return null
        val numbers = mutableSetOf<String>()
        var first: String? = null
        try {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} = ?",
                arrayOf(name.trim()),
                null,
            )?.use { c ->
                while (c.moveToNext()) {
                    val n = c.getString(0) ?: continue
                    if (numbers.add(digits(n)) && first == null) first = n
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "contacts: $e")
        }
        return if (numbers.size == 1) first else null
    }

    /** The number behind a contact's lookup link (a notification's person). */
    fun numberForContactUri(context: Context, uri: String): String? {
        if (!canReadContacts(context)) return null
        return try {
            val contact = ContactsContract.Contacts.lookupContact(context.contentResolver, Uri.parse(uri))
                ?: return null
            val id = contact.lastPathSegment ?: return null
            val numbers = mutableSetOf<String>()
            var first: String? = null
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
                "${ContactsContract.CommonDataKinds.Phone.CONTACT_ID} = ?",
                arrayOf(id),
                null,
            )?.use { c ->
                while (c.moveToNext()) {
                    val n = c.getString(0) ?: continue
                    if (numbers.add(digits(n)) && first == null) first = n
                }
            }
            if (numbers.size == 1) first else null
        } catch (e: Exception) {
            null
        }
    }

    /** Whether [number] is in Contacts (for "unknown numbers only"). */
    fun inContacts(context: Context, number: String): Boolean {
        if (!canReadContacts(context)) return true
        return try {
            context.contentResolver.query(
                Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number)),
                arrayOf(ContactsContract.PhoneLookup._ID),
                null, null, null,
            )?.use { it.count > 0 } ?: false
        } catch (e: Exception) {
            true
        }
    }
}
