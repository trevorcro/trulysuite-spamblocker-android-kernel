package org.unifiedhub.truly_telephony

import android.content.Context
import org.json.JSONObject
import org.unifiedhub.truly_shared_store.TrulySharedStore

/**
 * Each person's rules as the phone's side reads them (the user asked,
 * 2026-12-21: "Truly One as the one place to set every person's limits and
 * blocks, and Phone and SMS enforcing them"): ONE set for every Truly app
 * on the phone, kept in truly_shared_store's space "person_rules", which
 * each app keeps a copy of and hands its changes to the others. Set in Dart
 * (truly_person_rules' PersonRulesStore) by Truly Suite Phone, Truly Suite
 * SMS or Truly One; read here as calls and texts come, with the app closed,
 * so a rule set in any of them is honoured by whichever app has the role.
 *
 * A record's key is a number's last ten digits ([QuietRules.key]); its
 * value is PersonRules.toJson: {number?, name?, userId?, autoDelayMinutes?,
 * maxPerMinute?, unreadLimit?, askCallLength?, notifyThrottled?,
 * maxCallMinutes?, textCallWarning?, phoneRingtone?, phoneRingtoneName?,
 * smsSound?, smsSoundName?, blocks?: {callsOn?, callsUntil?, callsReply?,
 * callsText?, smsOn?, smsUntil?, smsReply?, smsDelayMin?, smsText?,
 * notifyWord?, unblockWord?}}. The key "*" holds the limits for everyone
 * (DefaultRules.toJson: maxPerMinute?, unreadLimit?, notifyThrottled?,
 * autoDelayMinutes?, maxCallMinutes?, askCallLength?, textCallWarning?).
 *
 * Read by [QuietRules] (Throttle, unseen limit, the throttle notice, the
 * sounds) and [ContactBans] (the bans), which no longer keep copies of
 * their own.
 */
object PersonRulesShared {
    /** truly_shared_store's space; Dart: PersonRulesStore.space. */
    const val SPACE = "person_rules"

    /** The key of the limits for everyone. */
    const val EVERYONE = "*"

    /** Every record that is there: key to its rules ("*" among them). */
    fun all(context: Context): Map<String, JSONObject> {
        val out = LinkedHashMap<String, JSONObject>()
        try {
            val records = TrulySharedStore.records(context, SPACE)
            for (key in records.keys()) {
                val r = records.optJSONObject(key) ?: continue
                if (!r.has("v")) continue
                try {
                    out[key] = JSONObject(r.getString("v"))
                } catch (e: Exception) {
                    // Not rules: left out.
                }
            }
        } catch (e: Exception) {
            // Nothing kept yet.
        }
        return out
    }

    /** The rules kept under [key], or null. */
    fun rules(context: Context, key: String): JSONObject? = try {
        val r = TrulySharedStore.records(context, SPACE).optJSONObject(key)
        if (r == null || !r.has("v")) null else JSONObject(r.getString("v"))
    } catch (e: Exception) {
        null
    }

    /** [address]'s own rules, or null (also for a short code or a name). */
    fun forAddress(context: Context, address: String?): JSONObject? {
        val k = address?.let { QuietRules.key(it) }.orEmpty()
        return if (k.length < 7) null else rules(context, k)
    }

    /** The limits for everyone, or null. */
    fun everyone(context: Context): JSONObject? = rules(context, EVERYONE)

    /**
     * [key]'s rules changed here by [change] (a ban lifted by its unblock
     * word), kept and handed to every installed sibling as any change is.
     */
    fun update(context: Context, key: String, change: (JSONObject) -> Unit) {
        val records = TrulySharedStore.records(context, SPACE)
        val r = records.optJSONObject(key) ?: return
        if (!r.has("v")) return
        val rules = try {
            JSONObject(r.getString("v"))
        } catch (e: Exception) {
            return
        }
        change(rules)
        // Never at or before the record it replaces: it would be dropped.
        val at = maxOf(System.currentTimeMillis(), r.optLong("at") + 1)
        TrulySharedStore.write(context, SPACE, key, rules.toString(), at)
    }

    /**
     * A sound as kept in a rule ("none", "phone:default", "phone:<uri>",
     * "app:<name>") as the ringer takes it: null for the phone's default,
     * "none" for Silenced, else the sound's uri (Dart: KeptTone.forRinger).
     */
    fun forRinger(stored: String?): String? {
        if (stored == null || stored.isEmpty()) return null
        if (stored == "none") return "none"
        if (stored == "phone:default" || !stored.startsWith("phone:")) return null
        return stored.substring("phone:".length)
    }
}
