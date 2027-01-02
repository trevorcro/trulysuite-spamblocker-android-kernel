package org.unifiedhub.truly_hide_block

import android.content.Context
import org.unifiedhub.truly_telephony.IncomingGate

/**
 * Block and Hide as truly_telephony's gate (named in this package's
 * manifest): the default SMS app's incoming texts (SmsDeliverReceiver) and
 * the default phone app's ringing calls (truly_dialer's in-call service)
 * ask it first. Spam Shield + Voicemail's call screening calls [HideBlock]
 * itself, with its spam verdict.
 */
object HideBlockGate : IncomingGate {
    override fun text(context: Context, address: String, body: String, at: Long): String? =
        HideBlock.onText(context, address, body, at)

    override fun call(context: Context, number: String?, at: Long): String? {
        if (HideBlock.modeOf(context, number) == null) return null
        // The phone app tells a hidden caller "busy" only when no sibling
        // screens calls (Spam Shield did it already then, with its spam check).
        return HideBlock.onCall(context, number, at, spam = false, tellsBusy = !HideBlock.siblingScreens(context))
    }

    override fun hiddenCallEnded(context: Context, number: String?, at: Long) {
        Thread { HideBlock.hiddenCallEnded(context.applicationContext, number, at) }.start()
    }
}
