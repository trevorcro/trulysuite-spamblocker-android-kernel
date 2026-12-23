package com.trulysuite.spamblocker

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.ContactsContract
import android.telecom.Call
import android.telecom.Connection
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Spam filtering (the user asked, 2026-10-21), decided in the call-screening
 * service ([StraightToVoicemail]) before a call rings, well inside Android's
 * few seconds, from what is on the phone only:
 *
 * * **The spam list**: numbers reported as spam in the user's country, kept
 *   by trulysuite.com and downloaded by the app (lib/services/spam_list.dart)
 *   into [LIST_FILE] ("TSL1": sorted numbers as deltas, each with a score).
 * * **Spoofed**: the carrier's caller check failed (Android 11+).
 * * **Hidden**: no number, or a private one.
 * * **Neighbour spoofing**: the user's own area code and first 3 digits, and
 *   not in Contacts (North American numbers, with the user's own number set).
 * * **Unknown international**: another country's code, not in Contacts.
 * * **The block list**: numbers the user marked as spam.
 *
 * Each rule does what the user chose: ring ([Action.ALLOW]), ring silently
 * ([Action.SILENCE]), go to voicemail ([Action.VOICEMAIL], turned away) or
 * [Action.BLOCK] (turned away, kept out of the call log and notifications
 * where Android allows). The block list comes first, then Contacts (who
 * always ring) and "Not spam" numbers, then the strongest of the rules that
 * match. A call any rule matches is never texted a voicemail link.
 *
 * The app's Dart side tells it the settings ([configure]).
 */
object SpamFilter {
    private const val TAG = "SpamFilter"
    private const val PREFS = "voicemail_spam"
    private const val LOG = "log"
    const val LIST_FILE = "spam_list.tsl"
    private const val LOG_KEEP = 100

    enum class Action { ALLOW, SILENCE, VOICEMAIL, BLOCK }

    /** What a rule matched, and what is done. [reason] null: no rule did. */
    data class Verdict(val action: Action, val reason: String?, val rule: String?) {
        val spam get() = rule != null
    }

    private val NOT_SPAM = Verdict(Action.ALLOW, null, null)

    /** The rules, with what each does until the user says otherwise. */
    private val DEFAULTS = mapOf(
        "list" to Action.SILENCE,
        "spoofed" to Action.VOICEMAIL,
        "hidden" to Action.ALLOW,
        "neighbour" to Action.SILENCE,
        "international" to Action.ALLOW,
        "blocked" to Action.BLOCK,
    )

    /** "Strict / Normal / Relaxed": the score a listed number needs. */
    private fun threshold(strictness: String) = when (strictness) {
        "strict" -> 1
        "relaxed" -> 160
        else -> 48
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ------------------------------------------------------------ settings

    /** The settings from Dart. */
    fun configure(context: Context, settings: Map<*, *>) {
        val actions = JSONObject()
        (settings["actions"] as? Map<*, *>)?.forEach { (k, v) -> actions.put("$k", "$v") }
        prefs(context).edit().apply {
            putBoolean("enabled", settings["enabled"] == true)
            putString("actions", actions.toString())
            putString("strictness", settings["strictness"] as? String ?: "normal")
            putString("ownNumber", settings["ownNumber"] as? String ?: "")
            putString("blocked", JSONArray((settings["blocked"] as? List<*>).orEmpty()).toString())
            putString("allowed", JSONArray((settings["allowed"] as? List<*>).orEmpty()).toString())
        }.apply()
    }

    fun enabled(context: Context) = prefs(context).getBoolean("enabled", false)

    private fun action(context: Context, rule: String): Action {
        val chosen = try {
            JSONObject(prefs(context).getString("actions", "{}") ?: "{}").optString(rule)
        } catch (e: Exception) {
            ""
        }
        return Action.values().firstOrNull { it.name.equals(chosen, ignoreCase = true) }
            ?: DEFAULTS[rule] ?: Action.ALLOW
    }

    private fun list(context: Context, key: String): Set<String> {
        val list = JSONArray(prefs(context).getString(key, "[]") ?: "[]")
        return (0 until list.length()).map { AutoReply.digits(list.optString(it)) }.filter { it.isNotEmpty() }.toSet()
    }

    // ------------------------------------------------------------ country

    /** The user's country (ISO 3166, upper case): the SIM's, the network's, the locale's. */
    fun country(context: Context): String {
        val phone = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        val found = listOfNotNull(
            phone?.simCountryIso,
            phone?.networkCountryIso,
            Locale.getDefault().country,
        ).firstOrNull { it.length == 2 }
        return (found ?: "US").uppercase(Locale.ROOT)
    }

    /** Countries' calling codes, for numbers written without one. */
    private val CODES = mapOf(
        "US" to "1", "CA" to "1", "GB" to "44", "IE" to "353", "AU" to "61", "NZ" to "64",
        "FR" to "33", "DE" to "49", "ES" to "34", "IT" to "39", "NL" to "31", "IN" to "91",
        "MX" to "52", "PH" to "63", "ZA" to "27",
    )

    private fun callingCode(country: String) = CODES[country]

    /**
     * [number] as E.164 digits (no "+"), with [country]'s code where it was
     * written without one; null when it cannot be told.
     */
    fun e164(number: String, country: String): String? {
        val trimmed = number.trim()
        val digits = trimmed.filter { it.isDigit() }
        if (digits.length < 7) return null
        if (trimmed.startsWith("+")) return digits
        if (digits.startsWith("00")) return digits.drop(2)
        val code = callingCode(country) ?: return null
        if (code == "1") {
            return when {
                digits.length == 10 -> "1$digits"
                digits.length == 11 && digits.startsWith("1") -> digits
                // "011" dials out of North America.
                digits.startsWith("011") -> digits.drop(3)
                else -> null
            }
        }
        return if (digits.startsWith("0")) code + digits.drop(1) else code + digits
    }

    /** Whether the number was written with its own country code. */
    private fun international(number: String) =
        number.trim().startsWith("+") || number.filter { it.isDigit() }.startsWith("00")

    // ------------------------------------------------------------ the list

    @Volatile private var numbers = LongArray(0)
    @Volatile private var scores = ByteArray(0)
    @Volatile private var loadedFrom = -1L
    @Volatile var builtAt = 0L
        private set

    fun listFile(context: Context) = File(context.applicationContext.filesDir, LIST_FILE)

    /** The list read in, again only when its file changed. */
    @Synchronized
    private fun ensureLoaded(context: Context) {
        val file = listFile(context)
        val stamp = if (file.exists()) file.lastModified() else 0L
        if (stamp == loadedFrom) return
        loadedFrom = stamp
        if (stamp == 0L) {
            numbers = LongArray(0)
            scores = ByteArray(0)
            return
        }
        try {
            val bytes = file.readBytes()
            if (bytes.size < 12 || String(bytes, 0, 4, Charsets.US_ASCII) != "TSL1") {
                throw IllegalStateException("not a TSL1 file")
            }
            val count = u32(bytes, 4).toInt()
            val built = u32(bytes, 8)
            val n = LongArray(count)
            val s = ByteArray(count)
            var at = 12
            var previous = 0L
            for (i in 0 until count) {
                var delta = 0L
                var shift = 0
                while (true) {
                    val b = bytes[at++].toInt() and 0xFF
                    delta = delta or ((b and 0x7F).toLong() shl shift)
                    if (b and 0x80 == 0) break
                    shift += 7
                }
                previous += delta
                n[i] = previous
                s[i] = bytes[at++]
            }
            numbers = n
            scores = s
            builtAt = built
            Log.i(TAG, "spam list: $count numbers")
        } catch (e: Exception) {
            Log.w(TAG, "spam list: $e")
            numbers = LongArray(0)
            scores = ByteArray(0)
        }
    }

    private fun u32(b: ByteArray, at: Int): Long =
        (b[at].toLong() and 0xFF) or ((b[at + 1].toLong() and 0xFF) shl 8) or
            ((b[at + 2].toLong() and 0xFF) shl 16) or ((b[at + 3].toLong() and 0xFF) shl 24)

    /** [e164]'s score on the list (0 when it is not there). */
    fun score(context: Context, e164: String): Int {
        ensureLoaded(context)
        val key = e164.toLongOrNull() ?: return 0
        val at = numbers.binarySearch(key)
        return if (at >= 0) scores[at].toInt() and 0xFF else 0
    }

    fun listSize(context: Context): Int {
        ensureLoaded(context)
        return numbers.size
    }

    // ------------------------------------------------------------ deciding

    /** Whether [number] is in Contacts; false without the permission. */
    private fun inContacts(context: Context, number: String): Boolean {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return try {
            context.contentResolver.query(
                Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number)),
                arrayOf(ContactsContract.PhoneLookup._ID),
                null, null, null,
            )?.use { it.count > 0 } ?: false
        } catch (e: Exception) {
            false
        }
    }

    /** What to do with the incoming call [details] from [number] (null: none shown). */
    fun decide(context: Context, details: Call.Details, number: String?): Verdict {
        if (!enabled(context)) return NOT_SPAM
        val hidden = number == null || AutoReply.digits(number).isEmpty() ||
            details.handlePresentation == TelecomManager.PRESENTATION_RESTRICTED ||
            details.handlePresentation == TelecomManager.PRESENTATION_UNKNOWN
        if (!hidden && number != null) {
            val key = AutoReply.digits(number)
            if (key in list(context, "blocked")) {
                return Verdict(action(context, "blocked"), "On your block list", "blocked")
            }
            if (inContacts(context, number)) return NOT_SPAM
            if (key in list(context, "allowed")) return NOT_SPAM
        }
        val matches = mutableListOf<Verdict>()
        fun match(rule: String, reason: String) = matches.add(Verdict(action(context, rule), reason, rule))
        if (hidden) {
            match("hidden", "Hidden number")
        } else if (number != null) {
            val country = country(context)
            val e164 = e164(number, country)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                details.callerNumberVerificationStatus == Connection.VERIFICATION_STATUS_FAILED
            ) {
                match("spoofed", "The carrier could not verify the number")
            }
            if (e164 != null) {
                val score = score(context, e164)
                if (score > 0 && score >= threshold(prefs(context).getString("strictness", "normal") ?: "normal")) {
                    match("list", "Reported as spam")
                }
                val own = prefs(context).getString("ownNumber", "").orEmpty().let { e164(it, country) }
                if (own != null && own.length == 11 && own.startsWith("1") &&
                    e164.length == 11 && e164 != own && e164.substring(0, 7) == own.substring(0, 7)
                ) {
                    match("neighbour", "Looks like your own number")
                }
                val code = callingCode(country)
                if (code != null && international(number) && !e164.startsWith(code)) {
                    match("international", "Unknown international number")
                }
            }
        }
        return matches.maxByOrNull { it.action.ordinal } ?: NOT_SPAM
    }

    // ------------------------------------------------------------ the log

    /** A call a rule matched, kept for Settings' "Blocked & silenced calls". */
    @Synchronized
    fun log(context: Context, number: String?, name: String?, verdict: Verdict, at: Long) {
        val p = prefs(context)
        val old = JSONArray(p.getString(LOG, "[]") ?: "[]")
        val kept = JSONArray()
        val from = maxOf(0, old.length() - (LOG_KEEP - 1))
        for (i in from until old.length()) kept.put(old.get(i))
        kept.put(JSONObject().apply {
            put("number", number ?: "")
            put("name", name ?: "")
            put("reason", verdict.reason ?: "")
            put("rule", verdict.rule ?: "")
            put("action", verdict.action.name.lowercase(Locale.ROOT))
            put("at", at)
        })
        p.edit().putString(LOG, kept.toString()).apply()
    }

    /** The name a later lookup found, put on the newest logged call from [number]. */
    @Synchronized
    fun nameLogged(context: Context, number: String, name: String) {
        val p = prefs(context)
        val list = JSONArray(p.getString(LOG, "[]") ?: "[]")
        val key = AutoReply.digits(number)
        for (i in list.length() - 1 downTo 0) {
            val call = list.optJSONObject(i) ?: continue
            if (AutoReply.digits(call.optString("number")) == key) {
                if (call.optString("name").isEmpty()) call.put("name", name)
                break
            }
        }
        p.edit().putString(LOG, list.toString()).apply()
    }

    fun logged(context: Context): String = prefs(context).getString(LOG, "[]") ?: "[]"

    fun clearLog(context: Context) = prefs(context).edit().putString(LOG, "[]").apply()
}
