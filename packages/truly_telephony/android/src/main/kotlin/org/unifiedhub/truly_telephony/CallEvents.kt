package org.unifiedhub.truly_telephony

import android.content.Context
import android.content.Intent

/**
 * Our other apps told of a call straight away, on the phone, with no
 * server (the user asked, 2026-10-24): a missed call goes to Truly Suite
 * Spam Blocker (its MissedCallReceiver), which texts the caller a
 * voicemail link. Only apps signed with our key may hear it
 * (com.trulysuite.permission.CALL_EVENTS); an app not installed hears
 * nothing.
 */
object CallEvents {
    const val ACTION_MISSED = "com.trulysuite.action.MISSED_CALL"
    const val ACTION_SEND_LINK = "com.trulysuite.action.SEND_VOICEMAIL_LINK"
    private const val VOICEMAIL_APP = "com.trulysuite.spamblocker"
    const val PERMISSION = "com.trulysuite.permission.CALL_EVENTS"
    const val EXTRA_NUMBER = "number"
    const val EXTRA_AT = "at"

    /** The apps that want to hear of missed calls. */
    private val LISTENERS = listOf(VOICEMAIL_APP)

    /** Whether Truly Suite Spam Blocker, our voicemail app, is installed. */
    fun voicemailAppInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(VOICEMAIL_APP, 0)
        true
    } catch (e: Exception) {
        false
    }

    /**
     * "Truly Voicemail" on a ringing call (the user asked, 2026-10-25): the
     * voicemail app makes the caller a voicemail link and texts it through
     * the default SMS app, now, whether or not its auto-reply is on.
     */
    fun sendVoicemailLink(context: Context, number: String) {
        if (number.isEmpty()) return
        try {
            context.sendBroadcast(
                Intent(ACTION_SEND_LINK)
                    .setPackage(VOICEMAIL_APP)
                    .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                    .putExtra(EXTRA_NUMBER, number)
                    .putExtra(EXTRA_AT, System.currentTimeMillis()),
                PERMISSION,
            )
        } catch (e: Exception) {
            android.util.Log.w("CallEvents", "voicemail link: $e")
        }
    }

    fun missed(context: Context, number: String) {
        if (number.isEmpty()) return
        val at = System.currentTimeMillis()
        for (app in LISTENERS) {
            try {
                context.sendBroadcast(
                    Intent(ACTION_MISSED)
                        .setPackage(app)
                        .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                        .putExtra(EXTRA_NUMBER, number)
                        .putExtra(EXTRA_AT, at),
                    PERMISSION,
                )
            } catch (e: Exception) {
                android.util.Log.w("CallEvents", "missed to $app: $e")
            }
        }
    }
}
