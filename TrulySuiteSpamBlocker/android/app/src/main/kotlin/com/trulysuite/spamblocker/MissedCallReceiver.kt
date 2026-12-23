package com.trulysuite.spamblocker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * A missed call, from Truly Suite Phone itself, on the phone, with no
 * server and no notification access (the user asked, 2026-10-24: the Phone
 * tells this app when a call was missed). Sent by truly_telephony's
 * CallEvents with the caller's number; only apps signed with our key may
 * send it (com.trulysuite.permission.CALL_EVENTS, the manifest). The same
 * call seen again through [MissedCallListener] counts once ([AutoReply]).
 */
class MissedCallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val number = intent.getStringExtra("number")?.takeIf { it.isNotBlank() } ?: return
        val at = intent.getLongExtra("at", 0L).takeIf { it > 0 } ?: System.currentTimeMillis()
        // Kept alive while the link is asked for and sent.
        val pending = goAsync()
        // "Truly Voicemail" tapped on the ringing call (the user asked,
        // 2026-10-25): the link now, auto-reply on or off.
        if (intent.action == ACTION_SEND_LINK) {
            AutoReply.sendLinkNow(context, number, at) { pending.finish() }
            CallerId.ended(context, number)
            return
        }
        if (intent.action != ACTION_MISSED) {
            pending.finish()
            return
        }
        AutoReply.called(context, number, null, at, missed = true, source = "phone") {
            pending.finish()
        }
        CallerId.ended(context, number)
    }

    companion object {
        const val ACTION_MISSED = "com.trulysuite.action.MISSED_CALL"
        const val ACTION_SEND_LINK = "com.trulysuite.action.SEND_VOICEMAIL_LINK"
    }
}
