package org.unifiedhub.truly_hub

import android.content.Context

/**
 * Clear notifications (the user asked, 2026-11-01): off unless the user
 * turns it on in Hub settings, then only for the apps they pick, each
 * "read" (cleared when its chat is read in the Hub) or "now" (cleared as
 * soon as the Hub has filed it). Kept here, on the phone's side, so
 * "now" works with the Hub closed. Only notifications the Hub filed are
 * ever cleared.
 */
object HubClearing {
    private const val PREFS = "truly_hub_clearing"
    private const val ENABLED = "enabled"
    private const val APP = "app."

    const val READ = "read"
    const val NOW = "now"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** [pkg]'s mode, or null: clearing off, or not picked for it. */
    fun modeOf(context: Context, pkg: String): String? {
        val p = prefs(context)
        if (!p.getBoolean(ENABLED, false)) return null
        return p.getString(APP + pkg, null)?.takeIf { it == READ || it == NOW }
    }

    /** The settings, for Dart: {enabled, apps: {package: mode}}. */
    fun get(context: Context): Map<String, Any?> {
        val p = prefs(context)
        val apps = p.all.filterKeys { it.startsWith(APP) }
            .mapKeys { it.key.removePrefix(APP) }
            .mapValues { it.value as? String }
            .filterValues { it == READ || it == NOW }
        return mapOf(ENABLED to p.getBoolean(ENABLED, false), "apps" to apps)
    }

    /** Saves them; an app with no mode (or another word) is not cleared. */
    fun set(context: Context, enabled: Boolean, apps: Map<String, String?>) {
        val e = prefs(context).edit().clear().putBoolean(ENABLED, enabled)
        for ((pkg, mode) in apps) if (mode == READ || mode == NOW) e.putString(APP + pkg, mode)
        e.apply()
    }
}
