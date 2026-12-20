package org.unifiedhub.truly_telephony

import android.content.Context
import android.util.Log
import org.json.JSONObject
import org.unifiedhub.truly_sms_request.TrulySmsRequest

/**
 * The timed rules (the user asked, 2026-12-18), as calls and texts come,
 * with the app closed: straight to voicemail and silenced texts, for one
 * number or everyone ("*"), each with an end (0: until turned off) and a
 * reply each caller or sender gets once while it is on.
 *
 * Set in Dart (truly_person_rules' TimedRules) and kept in
 * truly_shared_store's space "timed_rules", which every Truly app on the
 * phone keeps a copy of and hands its changes to the others. Read here
 * straight from this app's own copy: truly_shared_store's preferences
 * "truly_shared_store", one JSON string per space, {id: {"v": rule JSON,
 * "at": ms}} (a removed one has no "v"). Rule ids are "<kind>:<key>": kind
 * "voicemail", "silence" (texts) or "callsilence" (calls ring silently),
 * key a number's last ten digits or "*". A rule
 * past its end is ignored here even if no app has run since.
 *
 * - Calls: Truly Suite Phone as the phone app (truly_dialer's
 *   PhoneCalls.kt) and Spam Shield's call screening turn them away
 *   ([callRule]) and reply ([replyOnce]).
 * - Texts: Truly Suite SMS files them as usual but with no sound and no
 *   pop-up (SmsStore.notifyArrived, [textRule]) and replies ([onText]).
 */
object TimedRules {
    private const val TAG = "TimedRules"

    /** truly_shared_store's own preferences in this app (TrulySharedStore.kt). */
    private const val STORE_PREFS = "truly_shared_store"
    const val SPACE = "timed_rules"

    const val CALLS = "voicemail"
    const val TEXTS = "silence"
    const val CALL_SILENCE = "callsilence"
    const val EVERYONE = "*"

    /** What a reply is sent for, said with it (AutoReplies). */
    const val REASON = "timed rule reply"

    private const val PREFS = "timed_rules_replied"
    private const val KEEP_MS = 60L * 24 * 60 * 60 * 1000

    data class Rule(
        val kind: String,
        val key: String,
        val number: String,
        val name: String,
        val until: Long,
        val reply: String,
        val since: Long,
    )

    private fun record(context: Context, id: String): JSONObject? = try {
        val raw = context.applicationContext
            .getSharedPreferences(STORE_PREFS, Context.MODE_PRIVATE)
            .getString(SPACE, null)
        val r = raw?.let { JSONObject(it).optJSONObject(id) }
        if (r == null || !r.has("v")) null else JSONObject(r.getString("v"))
    } catch (e: Exception) {
        null
    }

    private fun rule(context: Context, kind: String, key: String, now: Long): Rule? {
        val o = record(context, "$kind:$key") ?: return null
        val until = o.optLong("until", 0)
        if (until > 0 && now >= until) return null
        return Rule(
            kind = kind,
            key = key,
            number = o.optString("number"),
            name = o.optString("name"),
            until = until,
            reply = o.optString("reply").trim(),
            since = o.optLong("since", 0),
        )
    }

    /** The rule of [kind] that applies to [address] now: their own, else everyone's. */
    fun applying(context: Context, kind: String, address: String?, now: Long = System.currentTimeMillis()): Rule? {
        val k = address?.let { QuietRules.key(it) }.orEmpty()
        val own = if (k.length >= 7) rule(context, kind, k, now) else null
        return own ?: rule(context, kind, EVERYONE, now)
    }

    /** Straight to voicemail for a call from [address] (null: withheld, everyone's only). */
    fun callRule(context: Context, address: String?, now: Long = System.currentTimeMillis()): Rule? =
        applying(context, CALLS, address, now)

    /** Silenced texts from [address]. */
    fun textRule(context: Context, address: String?, now: Long = System.currentTimeMillis()): Rule? =
        applying(context, TEXTS, address, now)

    /**
     * Silenced calls from [address] (Decline's "Temporarily Silence Them",
     * the user asked, 2026-12-18): the call still comes in and is shown,
     * so it can be answered, but with no ringtone and no vibration; a
     * missed call if not answered. Never a reply (the caller hears it
     * ring as usual).
     */
    fun callSilenceRule(context: Context, address: String?, now: Long = System.currentTimeMillis()): Rule? =
        applying(context, CALL_SILENCE, address, now)

    /** Whether a call from [address] comes in silently now. Never throws. */
    fun callSilenced(context: Context, address: String?): Boolean = try {
        callSilenceRule(context, address) != null
    } catch (e: Exception) {
        false
    }

    /**
     * [rule]'s reply to [address], at most once each time the rule is
     * turned on (its "since"), never to a short code or a name. Written
     * down before it goes: never twice, even after a crash. Never throws.
     */
    fun replyOnce(context: Context, rule: Rule, address: String) {
        try {
            if (rule.reply.isEmpty()) return
            val k = QuietRules.key(address)
            if (k.length < 7) return
            val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val sent = try {
                JSONObject(p.getString("sent", "{}") ?: "{}")
            } catch (e: Exception) {
                JSONObject()
            }
            val mark = "${rule.kind}:${rule.key}@${rule.since}"
            val people = sent.optJSONObject(mark) ?: JSONObject()
            if (people.has(k)) return
            val now = System.currentTimeMillis()
            people.put(k, now)
            sent.put(mark, people)
            // Old periods forgotten.
            for (old in sent.keys().asSequence().toList()) {
                val since = old.substringAfterLast('@').toLongOrNull() ?: 0L
                if (now - since > KEEP_MS) sent.remove(old)
            }
            p.edit().putString("sent", sent.toString()).apply()
            ReplyTexts.send(context, address, rule.reply, REASON)
        } catch (e: Exception) {
            Log.w(TAG, "reply: $e")
        }
    }

    /** A call from [address] was turned away by its rule: the reply, once. */
    fun onCallTurnedAway(context: Context, rule: Rule, address: String?) {
        if (address.isNullOrBlank()) return
        replyOnce(context, rule, address)
    }

    /** A text from [address] arrived: while silenced, the reply, once; never to an automatic reply. */
    fun onText(context: Context, address: String, body: String) {
        val rule = textRule(context, address) ?: return
        val said = body.trim().uppercase()
        if (said.startsWith("AUTOMATIC REPLY") || said.contains("(AUTOMATIC REPLY)") ||
            said.startsWith("THIS IS AN AUTOMATED REPLY") || said.startsWith("AUTO-REPLY")
        ) {
            return
        }
        replyOnce(context, rule, address)
    }
}

/**
 * A text an app sends by itself (a rule's reply, a ban's call reply), out
 * in the open: as the default SMS app through [AutoReplies] (in the
 * conversation, a notification, a bar in every Truly app); otherwise our
 * default SMS app is asked to (truly_sms_request's TrulySmsRequest, under
 * the signature permission SEND_AUTO_REPLY), as Spam Shield does. When
 * neither can, it is not sent (the screen where the rule is set says
 * replies need Truly Suite SMS). [SmsStore.send] alone sent nothing from
 * the Phone, which is never the SMS app (found 2026-12-18).
 */
object ReplyTexts {
    private const val TAG = "ReplyTexts"

    /** Whether it went, or was handed to our SMS app. */
    fun send(context: Context, address: String, body: String, reason: String): Boolean {
        if (body.isBlank()) return false
        if (SmsStore.isDefault(context)) {
            return AutoReplies.send(context, address, body, null, reason) == AutoReplies.RESULT_SENT
        }
        val ours = TrulySmsRequest.oursIfDefault(context)
        if (ours == null) {
            Log.w(TAG, "no texting app of ours is the default: not sent")
            return false
        }
        TrulySmsRequest.askOurs(context, ours, address, body, appName(context), reason) { code ->
            if (code != TrulySmsRequest.RESULT_SENT) Log.w(TAG, "$ours did not send it ($code)")
        }
        return true
    }

    private fun appName(context: Context): String = try {
        context.packageManager.getApplicationLabel(context.applicationInfo).toString()
    } catch (e: Exception) {
        "Truly Suite"
    }
}
