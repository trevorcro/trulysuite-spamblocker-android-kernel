package org.unifiedhub.truly_hide_block

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.role.RoleManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.CallLog
import android.provider.Telephony
import android.telecom.TelecomManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import org.unifiedhub.truly_sms_request.TrulySmsRequest
import org.unifiedhub.truly_telephony.AutoReplies
import org.unifiedhub.truly_telephony.ContactNames
import org.unifiedhub.truly_telephony.SmsStore
import java.util.concurrent.Executors

/**
 * Block and Hide (the user asked, 2026-11-16), for Truly Suite SMS, Spam
 * Shield + Voicemail and Truly Suite Phone alike:
 *
 * - **Block**: their calls are turned away and their texts dropped, with no
 *   notice of any kind; each kept in the Blocked log.
 * - **Hide**: their calls do not ring (on their side they ring and ring, as
 *   if no one is there) and show nothing; their texts are kept aside, with
 *   no notification and out of the conversations, until unhidden (then
 *   filed into the conversation by the texting app). Nothing goes back to
 *   them that shows they were seen. Optionally, per person, **tell them
 *   I'm extremely busy**: one automatic text at most every 24 hours, sent
 *   by Truly Suite SMS when it is the default SMS app, else offered in a
 *   notification that opens the phone's texting app with it written in.
 *
 * Each app keeps its own copy of the rules and its own records, and shares
 * them with its installed siblings through [HideBlockProvider] (signature
 * permission com.trulysuite.permission.HIDE_BLOCK): a rule changed in one is
 * pushed to the others at once and pulled again whenever the screen opens,
 * newest change winning; the records are read from every sibling when
 * shown. Enforcement happens where the role is: calls in the app with the
 * call-screening role (Spam Shield) and in the default phone app (the
 * Phone), texts in the default SMS app (Truly Suite SMS).
 */
object HideBlock {
    private const val TAG = "HideBlock"
    private const val PREFS = "truly_hide_block"
    private const val RULES = "rules"
    private const val LOG = "log"
    private const val LOG_KEEP = 1000

    const val BLOCK = "block"
    const val HIDE = "hide"
    const val NONE = "none"

    /** Our apps that share Block and Hide. */
    val SIBLINGS = listOf("com.trulysuite.sms", "com.trulysuite.spamblocker", "com.trulysuite.phone")

    /** The automatic "busy" text (the user's example words, 2026-11-16). */
    const val BUSY_TEXT =
        "I'm extremely busy right now — your calls and messages have been put aside until I can get to them."
    private const val BUSY_EVERY_MS = 24L * 60 * 60 * 1000
    private const val BUSY_CHANNEL = "truly_hide_block_busy"

    private val work = Executors.newSingleThreadExecutor()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The last ten digits, how a number is matched. */
    fun key(number: String?): String = number.orEmpty().filter { it.isDigit() }.takeLast(10)

    // ---------------------------------------------------------------- rules

    @Synchronized
    private fun rulesJson(context: Context): JSONObject = try {
        JSONObject(prefs(context).getString(RULES, "{}") ?: "{}")
    } catch (e: Exception) {
        JSONObject()
    }

    @Synchronized
    private fun saveRules(context: Context, rules: JSONObject) {
        prefs(context).edit().putString(RULES, rules.toString()).apply()
    }

    /** Every rule, removed ones ([NONE]) too, as kept. */
    fun rules(context: Context): List<JSONObject> {
        val all = rulesJson(context)
        return all.keys().asSequence().mapNotNull { all.optJSONObject(it) }.toList()
    }

    /** [number]'s mode now: [BLOCK], [HIDE] or null. */
    fun modeOf(context: Context, number: String?): String? {
        val k = key(number)
        if (k.length < 7) return null
        val mode = rulesJson(context).optJSONObject(k)?.optString("mode")
        return if (mode == BLOCK || mode == HIDE) mode else null
    }

    /**
     * The user set [number]'s rule here ([mode] [BLOCK], [HIDE] or [NONE];
     * [busy] the "tell them I'm busy" switch): kept, then pushed to every
     * installed sibling.
     */
    fun setRule(context: Context, number: String, name: String?, mode: String, busy: Boolean) {
        val k = key(number)
        if (k.length < 7) return
        val old = rulesJson(context).optJSONObject(k)
        val rule = JSONObject().apply {
            put("key", k)
            put("number", number)
            put("name", name ?: old?.optString("name").orEmpty())
            put("mode", mode)
            put("busy", busy && mode == HIDE)
            put("updatedAt", System.currentTimeMillis())
            put("busySentAt", old?.optLong("busySentAt") ?: 0L)
        }
        merge(context, rule)
        push(context, rule)
    }

    /**
     * [rule] taken in (this app's change, or a sibling's through the
     * provider): the newer change wins; the last busy text's time is the
     * latest either knows. A hidden person unhidden has their kept texts
     * filed into the conversation, when this app is the texting app.
     */
    fun merge(context: Context, rule: JSONObject) {
        val k = key(rule.optString("key").ifEmpty { rule.optString("number") })
        if (k.length < 7) return
        val wasHidden: Boolean
        synchronized(this) {
            val all = rulesJson(context)
            val old = all.optJSONObject(k)
            wasHidden = old?.optString("mode") == HIDE
            val newer = old == null || rule.optLong("updatedAt") >= old.optLong("updatedAt")
            val kept = if (newer) JSONObject(rule.toString()) else old!!
            kept.put("key", k)
            kept.put("busySentAt", maxOf(rule.optLong("busySentAt"), old?.optLong("busySentAt") ?: 0L))
            all.put(k, kept)
            saveRules(context, all)
        }
        if (wasHidden && modeOf(context, k) != HIDE) fileHiddenTexts(context, k)
    }

    /** Every sibling told of [rule] (in the background; a missing one is skipped). */
    private fun push(context: Context, rule: JSONObject) {
        val app = context.applicationContext
        work.execute {
            for (sibling in SIBLINGS) {
                if (sibling == app.packageName) continue
                try {
                    app.contentResolver.insert(uri(sibling, "rules"), values(rule))
                } catch (e: Exception) {
                    // Not installed, or not signed with our key: skipped.
                }
            }
        }
    }

    /** Every installed sibling's rules taken in (newest change wins). */
    fun pull(context: Context) {
        for (sibling in SIBLINGS) {
            if (sibling == context.packageName) continue
            try {
                context.contentResolver.query(uri(sibling, "rules"), null, null, null, null)?.use { c ->
                    while (c.moveToNext()) merge(context, rowToJson(c))
                }
            } catch (e: Exception) {
                // Not installed, or not ours.
            }
        }
    }

    fun uri(app: String, path: String): Uri = Uri.parse("content://$app.hideblock/$path")

    val RULE_COLUMNS = arrayOf("key", "number", "name", "mode", "busy", "updatedAt", "busySentAt")

    fun values(rule: JSONObject) = ContentValues().apply {
        put("key", rule.optString("key"))
        put("number", rule.optString("number"))
        put("name", rule.optString("name"))
        put("mode", rule.optString("mode"))
        put("busy", if (rule.optBoolean("busy")) 1 else 0)
        put("updatedAt", rule.optLong("updatedAt"))
        put("busySentAt", rule.optLong("busySentAt"))
    }

    fun valuesToJson(v: ContentValues) = JSONObject().apply {
        put("key", v.getAsString("key") ?: "")
        put("number", v.getAsString("number") ?: "")
        put("name", v.getAsString("name") ?: "")
        put("mode", v.getAsString("mode") ?: NONE)
        put("busy", (v.getAsInteger("busy") ?: 0) == 1)
        put("updatedAt", v.getAsLong("updatedAt") ?: 0L)
        put("busySentAt", v.getAsLong("busySentAt") ?: 0L)
    }

    private fun rowToJson(c: android.database.Cursor) = JSONObject().apply {
        fun s(n: String) = c.getColumnIndex(n).takeIf { it >= 0 }?.let { c.getString(it) }.orEmpty()
        fun l(n: String) = c.getColumnIndex(n).takeIf { it >= 0 }?.let { c.getLong(it) } ?: 0L
        put("key", s("key"))
        put("number", s("number"))
        put("name", s("name"))
        put("mode", s("mode").ifEmpty { NONE })
        put("busy", l("busy") == 1L)
        put("updatedAt", l("updatedAt"))
        put("busySentAt", l("busySentAt"))
    }

    // ------------------------------------------------------------------ log

    @Synchronized
    private fun logJson(context: Context): JSONArray = try {
        JSONArray(prefs(context).getString(LOG, "[]") ?: "[]")
    } catch (e: Exception) {
        JSONArray()
    }

    /** This app's records, oldest first: {id, kind call/sms, mode, number, name, body, at, app}. */
    fun log(context: Context): List<JSONObject> {
        val list = logJson(context)
        return (0 until list.length()).mapNotNull { list.optJSONObject(it) }
    }

    @Synchronized
    fun record(context: Context, kind: String, mode: String, number: String?, body: String?, at: Long) {
        val list = logJson(context)
        list.put(JSONObject().apply {
            put("id", "${context.packageName}:$at:${key(number)}:$kind")
            put("kind", kind)
            put("mode", mode)
            put("number", number.orEmpty())
            put("name", nameFor(context, number).orEmpty())
            put("body", body.orEmpty())
            put("at", at)
            put("app", context.packageName)
        })
        val kept = JSONArray()
        for (i in maxOf(0, list.length() - LOG_KEEP) until list.length()) kept.put(list.get(i))
        prefs(context).edit().putString(LOG, kept.toString()).apply()
    }

    /** Records for [k] (a number's key) cleared, or every one when null; how many. */
    @Synchronized
    fun clearLog(context: Context, k: String?): Int {
        val list = logJson(context)
        val kept = JSONArray()
        var gone = 0
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            if (k == null || key(o.optString("number")) == k) gone++ else kept.put(o)
        }
        prefs(context).edit().putString(LOG, kept.toString()).apply()
        return gone
    }

    private fun nameFor(context: Context, number: String?): String? {
        val k = key(number)
        val ruled = rulesJson(context).optJSONObject(k)?.optString("name")
        if (!ruled.isNullOrBlank()) return ruled
        return try {
            if (number.isNullOrBlank()) null else ContactNames.lookup(context, number)
        } catch (e: Exception) {
            null
        }
    }

    // --------------------------------------------------------- what it holds

    /** What this app can enforce now (for the screen's "who stops what"). */
    fun status(context: Context): Map<String, Any?> {
        val screening = try {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                context.getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_CALL_SCREENING) == true
        } catch (e: Exception) {
            false
        }
        val dialer = try {
            context.getSystemService(TelecomManager::class.java)?.defaultDialerPackage == context.packageName
        } catch (e: Exception) {
            false
        }
        return mapOf(
            "app" to context.packageName,
            "label" to label(context),
            "screening" to screening,
            "dialer" to dialer,
            "sms" to isTextingApp(context),
        )
    }

    fun isTextingApp(context: Context): Boolean = try {
        TrulySmsRequest.holdsSmsRole(context) ||
            Telephony.Sms.getDefaultSmsPackage(context) == context.packageName
    } catch (e: Exception) {
        false
    }

    private fun label(context: Context): String = try {
        context.packageManager.getApplicationLabel(context.applicationInfo).toString()
    } catch (e: Exception) {
        context.packageName
    }

    /** Whether an installed sibling holds the call-screening role (it handles calls first). */
    fun siblingScreens(context: Context): Boolean = SIBLINGS.any { sibling ->
        if (sibling == context.packageName) return@any false
        try {
            context.contentResolver.query(uri(sibling, "status"), null, null, null, null)?.use { c ->
                c.moveToFirst() && c.getInt(c.getColumnIndexOrThrow("screening")) == 1
            } ?: false
        } catch (e: Exception) {
            false
        }
    }

    // ---------------------------------------------------------- enforcement

    /**
     * An incoming call from [number]: its mode ([BLOCK], [HIDE] or null),
     * recorded when blocked or hidden, and a hidden caller told "busy" when
     * that is on (never one [spam] matched; [tellsBusy] false when another
     * app handles it).
     */
    fun onCall(context: Context, number: String?, at: Long, spam: Boolean, tellsBusy: Boolean = true): String? {
        val mode = modeOf(context, number) ?: return null
        record(context, "call", mode, number, null, at)
        if (mode == HIDE && !spam && tellsBusy && number != null) tellBusy(context, number)
        return mode
    }

    /** A text arriving at the default SMS app: kept aside when blocked or hidden. */
    fun onText(context: Context, address: String, body: String, at: Long): String? {
        val mode = modeOf(context, address) ?: return null
        record(context, "sms", mode, address, body, at)
        if (mode == HIDE) tellBusy(context, address)
        return mode
    }

    /**
     * A hidden call rang out at the default phone app: taken out of the
     * phone's call log, so it shows nowhere but the hidden list (the Phone
     * holds WRITE_CALL_LOG; elsewhere nothing is touched).
     */
    fun hiddenCallEnded(context: Context, number: String?, at: Long) {
        if (number.isNullOrBlank()) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CALL_LOG) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        try {
            // The call log's row for it, written as the call ended.
            Thread.sleep(1500)
            context.contentResolver.delete(
                CallLog.Calls.CONTENT_URI,
                "${CallLog.Calls.NUMBER} = ? AND ${CallLog.Calls.DATE} >= ?",
                arrayOf(number, (at - 10 * 60 * 1000).toString()),
            )
        } catch (e: Exception) {
            Log.w(TAG, "call log: $e")
        }
    }

    /**
     * The texts kept aside from [k], filed into their conversation (as they
     * came, unread) and taken off the list: only the default SMS app may.
     */
    @Synchronized
    fun fileHiddenTexts(context: Context, k: String) {
        if (!SmsStore.isDefault(context)) return
        val list = logJson(context)
        val kept = JSONArray()
        var filed = 0
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            if (o.optString("kind") == "sms" && o.optString("mode") == HIDE && key(o.optString("number")) == k) {
                try {
                    context.contentResolver.insert(
                        Telephony.Sms.Inbox.CONTENT_URI,
                        ContentValues().apply {
                            put(Telephony.Sms.ADDRESS, o.optString("number"))
                            put(Telephony.Sms.BODY, o.optString("body"))
                            put(Telephony.Sms.DATE, o.optLong("at"))
                            put(Telephony.Sms.READ, 0)
                            put(Telephony.Sms.SEEN, 1)
                        },
                    )
                    filed++
                    continue
                } catch (e: Exception) {
                    Log.w(TAG, "file: $e")
                }
            }
            kept.put(o)
        }
        prefs(context).edit().putString(LOG, kept.toString()).apply()
        if (filed > 0) SmsStore.changed(context, mapOf("kind" to "changed"))
    }

    // ----------------------------------------------------------------- busy

    /**
     * "I'm extremely busy" to hidden [number], when their rule says so and
     * none went in the last 24 hours (the time shared with the siblings, so
     * a call and a text do not both send one).
     */
    fun tellBusy(context: Context, number: String) {
        val k = key(number)
        val rule = synchronized(this) {
            val all = rulesJson(context)
            val rule = all.optJSONObject(k) ?: return
            if (rule.optString("mode") != HIDE || !rule.optBoolean("busy")) return
            val now = System.currentTimeMillis()
            if (now - rule.optLong("busySentAt") < BUSY_EVERY_MS) return
            rule.put("busySentAt", now)
            all.put(k, rule)
            saveRules(context, all)
            JSONObject(rule.toString())
        }
        push(context, rule)
        val from = label(context)
        if (SmsStore.isDefault(context)) {
            // This app is the texting app (Truly Suite SMS): sent now, marked
            // "Sent automatically" in the conversation.
            AutoReplies.send(context, number, BUSY_TEXT, from, REASON)
            return
        }
        val ours = TrulySmsRequest.oursIfDefault(context)
        if (ours != null) {
            TrulySmsRequest.askOurs(context, ours, number, BUSY_TEXT, from, REASON) { code ->
                if (code != TrulySmsRequest.RESULT_SENT) offerBusy(context, number, rule.optString("name"))
            }
        } else {
            offerBusy(context, number, rule.optString("name"))
        }
    }

    private const val REASON = "busy, calls and messages put aside"

    /** "Tell <them> you're busy?": a tap opens the phone's texting app, the text written in. */
    private fun offerBusy(context: Context, number: String, name: String?) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && manager.getNotificationChannel(BUSY_CHANNEL) == null) {
            manager.createNotificationChannel(
                NotificationChannel(BUSY_CHANNEL, "Hidden people: busy text", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Telling a hidden person you are busy, when your texting app cannot send it by itself"
                },
            )
        }
        val who = name?.takeIf { it.isNotBlank() } ?: number
        val compose = TrulySmsRequest.composeIntent(context, number, BUSY_TEXT)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val id = ("busy" + key(number)).hashCode()
        val tap = PendingIntent.getActivity(
            context, id, compose, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notice = NotificationCompat.Builder(context, BUSY_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle("Tell $who you're busy?")
            .setContentText("Tap to send: $BUSY_TEXT")
            .setStyle(NotificationCompat.BigTextStyle().bigText("Tap to open your texting app with this written in:\n$BUSY_TEXT"))
            .setContentIntent(tap)
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(id, notice)
        } catch (e: SecurityException) {
            Log.w(TAG, "notify: $e")
        }
    }
}
