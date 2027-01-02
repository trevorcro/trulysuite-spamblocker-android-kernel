package com.trulysuite.spamblocker

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject

/**
 * Missed calls with no notification access and no call log (the user
 * asked, 2026-11-16, splitting SMS + Spam Shield in two for Google Play):
 * from the calls this app already screens (StraightToVoicemail, the
 * call-screening role) and the phone's call state (READ_PHONE_STATE).
 *
 * 1. A call screened and let ring is watched ([watch]), with its number,
 *    the name caller ID gave it and whether a spam rule matched.
 * 2. The phone going off-hook while it is watched means it was answered.
 * 3. The phone back to idle: a watched call that rang and was never
 *    off-hook was missed (or declined), and goes to [AutoReply.called],
 *    which texts the caller a voicemail link if auto-reply is on and the
 *    call was not spam.
 *
 * A call screened while another is going on (call waiting) is not
 * watched: the phone is already off-hook, so answered and missed look the
 * same, and no text goes rather than a wrong one. Without the
 * call-screening role no call is screened, so none is watched.
 */
object MissedCalls {
    private const val TAG = "MissedCalls"
    private const val PREFS = "voicemail_missed_calls"
    private const val WATCHED = "watched"

    /** Older than this, a watched call is dropped unanswered (a lost broadcast). */
    private const val WATCH_MS = 15L * 60 * 1000

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun canReadState(context: Context) =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) ==
            PackageManager.PERMISSION_GRANTED

    /** Whether the phone is idle now (no call ringing or going on); null when unknown. */
    private fun idle(context: Context): Boolean? = try {
        if (!canReadState(context)) {
            null
        } else {
            @Suppress("DEPRECATION")
            (context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager)
                ?.callState == TelephonyManager.CALL_STATE_IDLE
        }
    } catch (e: Exception) {
        null
    }

    /** An incoming call screened at [at] and let ring. */
    @Synchronized
    fun watch(context: Context, number: String?, name: String?, at: Long, spam: Boolean) {
        if (number.isNullOrBlank()) return
        // Call waiting (or unknown): not watched.
        if (idle(context) != true) return
        val list = read(context)
        list.put(JSONObject().apply {
            put("number", number)
            put("name", name ?: "")
            put("at", at)
            put("spam", spam)
            put("answered", false)
        })
        write(context, list)
    }

    /** The phone's call state changed to [state] (TelephonyManager.EXTRA_STATE_*). */
    @Synchronized
    fun stateChanged(context: Context, state: String?, done: () -> Unit) {
        val list = read(context)
        when (state) {
            TelephonyManager.EXTRA_STATE_OFFHOOK -> {
                for (i in 0 until list.length()) list.optJSONObject(i)?.put("answered", true)
                write(context, list)
                done()
            }
            TelephonyManager.EXTRA_STATE_IDLE -> {
                write(context, JSONArray())
                val now = System.currentTimeMillis()
                val missed = (0 until list.length()).mapNotNull { list.optJSONObject(it) }
                    .filter { now - it.optLong("at") < WATCH_MS }
                for (call in missed) CallerId.ended(context, call.optString("number"))
                val unanswered = missed.filter { !it.optBoolean("answered") }
                if (unanswered.isEmpty()) {
                    done()
                    return
                }
                var left = unanswered.size
                for (call in unanswered) {
                    AutoReply.called(
                        context,
                        call.optString("number"),
                        call.optString("name").ifBlank { null },
                        call.optLong("at"),
                        missed = true,
                        source = "screening",
                        spam = call.optBoolean("spam"),
                    ) {
                        synchronized(this) {
                            left -= 1
                            if (left == 0) done()
                        }
                    }
                }
            }
            else -> done()
        }
    }

    private fun read(context: Context): JSONArray = try {
        JSONArray(prefs(context).getString(WATCHED, "[]") ?: "[]")
    } catch (e: Exception) {
        JSONArray()
    }

    private fun write(context: Context, list: JSONArray) {
        prefs(context).edit().putString(WATCHED, list.toString()).apply()
    }
}

/**
 * The phone's call state (android.intent.action.PHONE_STATE, sent to apps
 * holding READ_PHONE_STATE, the app closed too): hands it to [MissedCalls].
 * The incoming number in it (only for apps with the call log) is never
 * read: the number comes from the screened call.
 */
class CallStateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        val pending = goAsync()
        try {
            MissedCalls.stateChanged(context, intent.getStringExtra(TelephonyManager.EXTRA_STATE)) {
                pending.finish()
            }
        } catch (e: Exception) {
            Log.w("CallStateReceiver", "state: $e")
            pending.finish()
        }
    }
}
