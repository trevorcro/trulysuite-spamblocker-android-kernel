package org.unifiedhub.truly_telephony

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log

/**
 * A say over each incoming text and call, from a package the app chose
 * (the user asked, 2026-11-16: Block and Hide, one implementation in
 * truly_hide_block, used by Truly Suite SMS, Spam Shield + Voicemail and
 * Truly Suite Phone). truly_telephony (the SMS receiver) and truly_dialer
 * (the in-call service) ask every gate; they never depend on the package
 * behind it, so an app without one (the Hub) has no gate and nothing
 * changes there.
 *
 * A gate is named in a manifest with meta-data
 * `org.unifiedhub.truly_telephony.gate.<name>` = a Kotlin object or a class
 * with a no-argument constructor implementing [IncomingGate].
 */
interface IncomingGate {
    /**
     * A text from [address] arriving now (only the default SMS app hears
     * one): "block" or "hide" when the gate takes it (kept by the gate, not
     * filed in the inbox, no notification), or null to let it in.
     */
    fun text(context: Context, address: String, body: String, at: Long): String? = null

    /**
     * A call ringing from [number] (the default phone app's in-call service):
     * "block" to turn it away, "hide" to let it ring out unseen and unheard,
     * or null to ring as usual.
     */
    fun call(context: Context, number: String?, at: Long): String? = null

    /** A call this gate said "hide" to ended, never answered. */
    fun hiddenCallEnded(context: Context, number: String?, at: Long) {}
}

object IncomingGates {
    private const val TAG = "IncomingGates"
    const val META = "org.unifiedhub.truly_telephony.gate."

    @Volatile
    private var loaded: List<IncomingGate>? = null

    /** The gates this app's manifest names, read once. */
    fun all(context: Context): List<IncomingGate> {
        loaded?.let { return it }
        val found = mutableListOf<IncomingGate>()
        try {
            val info = context.packageManager.getApplicationInfo(
                context.packageName, PackageManager.GET_META_DATA,
            )
            val meta = info.metaData
            if (meta != null) {
                for (key in meta.keySet()) {
                    if (!key.startsWith(META)) continue
                    val name = meta.getString(key) ?: continue
                    gate(name)?.let { found.add(it) }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "gates: $e")
        }
        loaded = found
        return found
    }

    private fun gate(name: String): IncomingGate? = try {
        val type = Class.forName(name)
        val instance = try {
            type.getField("INSTANCE").get(null)
        } catch (e: NoSuchFieldException) {
            type.getDeclaredConstructor().newInstance()
        }
        instance as? IncomingGate
    } catch (e: Exception) {
        Log.w(TAG, "gate $name: $e")
        null
    }

    fun text(context: Context, address: String, body: String, at: Long): String? =
        all(context).firstNotNullOfOrNull {
            try {
                it.text(context, address, body, at)
            } catch (e: Exception) {
                Log.w(TAG, "text: $e")
                null
            }
        }

    fun call(context: Context, number: String?, at: Long): String? =
        all(context).firstNotNullOfOrNull {
            try {
                it.call(context, number, at)
            } catch (e: Exception) {
                Log.w(TAG, "call: $e")
                null
            }
        }

    fun hiddenCallEnded(context: Context, number: String?, at: Long) {
        for (gate in all(context)) {
            try {
                gate.hiddenCallEnded(context, number, at)
            } catch (e: Exception) {
                Log.w(TAG, "ended: $e")
            }
        }
    }
}
