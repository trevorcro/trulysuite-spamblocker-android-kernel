package org.unifiedhub.truly_telephony

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import org.json.JSONArray
import org.json.JSONObject

/**
 * Texts our other apps ask this one to send, never out of sight (the user
 * asked, 2026-10-22: "DO NOT DO THIS TOTALLY BEHIND THE SCENES"). Any app
 * with truly_sms has this receiver (truly_sms's manifest declares it, under
 * the signature permission com.trulysuite.permission.SEND_AUTO_REPLY, so
 * only our own apps can ask): Spam Shield + Voicemail, after a missed
 * call, asks the default SMS app, when it is one of ours (Truly Suite SMS,
 * split from it on 2026-11-16), to text the caller their voicemail link,
 * which it hands over in "body": the texting app needs no internet.
 *
 * Sent only while this app is the phone's default SMS app (Android lets
 * only that app send) through [SmsStore.send], which files it in the sent
 * box, so it shows in the conversation with them. Then, each time:
 *   - a system notification the user dismisses ("Text sent automatically"),
 *     which opens that conversation;
 *   - a notice in this app's truly_notices provider, which every Truly app
 *     shows as a bar until it is dismissed in any of them;
 *   - a record of it ([sent]), so the conversation marks the text "Sent
 *     automatically by <app>".
 *
 * Extras: "address" (one number), "body", "from_app" (the asking app's
 * name), "reason" ("missed call voicemail link"). Answers [RESULT_SENT],
 * [RESULT_NOT_DEFAULT] or [RESULT_BAD] when sent ordered.
 */
class AutoReplyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != AutoReplies.ACTION && intent.action != AutoReplies.OLD_ACTION) return
        resultCode = AutoReplies.send(
            context,
            address = intent.getStringExtra("address").orEmpty(),
            body = intent.getStringExtra("body").orEmpty(),
            fromApp = intent.getStringExtra("from_app"),
            reason = intent.getStringExtra("reason"),
        )
    }
}

object AutoReplies {
    const val ACTION = "com.trulysuite.action.SEND_AUTO_REPLY"

    /** Truly Suite SMS App's own action, before every app with truly_sms had this receiver. */
    const val OLD_ACTION = "com.trulysuite.sms.SEND_AUTO_REPLY"
    const val PERMISSION = "com.trulysuite.permission.SEND_AUTO_REPLY"

    const val RESULT_SENT = 1
    const val RESULT_NOT_DEFAULT = 2
    const val RESULT_BAD = 3

    private const val TAG = "AutoReplies"
    private const val PREFS = "truly_auto_replies"
    private const val SENT = "sent"
    private const val CHANNEL = "truly_auto_sent"
    private const val KEEP = 200

    /**
     * Sends [body] to [address] for [fromApp] (this app itself, or another
     * of ours that asked), out in the open as above; one of the results.
     */
    fun send(context: Context, address: String, body: String, fromApp: String?, reason: String?): Int {
        // One number only: a list would go out as a group message.
        val to = address.trim().substringBefore(',').substringBefore(';').trim()
        val text = body.trim()
        if (to.count { it.isDigit() } < 3 || text.isEmpty()) return RESULT_BAD
        if (!SmsStore.isDefault(context)) return RESULT_NOT_DEFAULT
        val from = fromApp?.trim().takeUnless { it.isNullOrEmpty() } ?: appName(context)
        return try {
            SmsStore.send(context, to, text)
            val at = System.currentTimeMillis()
            remember(context, to, text, from, reason, at)
            // Spam Shield's "On the phone" text: their answer is awaited.
            if (reason == CallbackOffers.REASON) CallbackOffers.offered(context, to, at)
            notifySent(context, to, text, from)
            notice(context, to, text, from, at)
            RESULT_SENT
        } catch (e: Exception) {
            Log.w(TAG, "send: $e")
            RESULT_BAD
        }
    }

    /**
     * The texts sent this way, newest last: {address, body, at, fromApp,
     * reason}, for a conversation to mark them (SmsChannel "autoSent").
     */
    fun sent(context: Context): List<Map<String, Any?>> {
        val list = read(context)
        return (0 until list.length()).mapNotNull { i ->
            val o = list.optJSONObject(i) ?: return@mapNotNull null
            mapOf(
                "address" to o.optString("address"),
                "body" to o.optString("body"),
                "at" to o.optLong("at"),
                "fromApp" to o.optString("fromApp"),
                "reason" to o.optString("reason"),
            )
        }
    }

    private fun read(context: Context): JSONArray = try {
        JSONArray(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(SENT, "[]"))
    } catch (e: Exception) {
        JSONArray()
    }

    private fun remember(context: Context, to: String, body: String, from: String, reason: String?, at: Long) {
        val list = read(context)
        list.put(
            JSONObject()
                .put("address", to)
                .put("body", body)
                .put("at", at)
                .put("fromApp", from)
                .put("reason", reason ?: ""),
        )
        val kept = JSONArray()
        for (i in maxOf(0, list.length() - KEEP) until list.length()) kept.put(list.get(i))
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(SENT, kept.toString()).apply()
    }

    /** "Text sent automatically": up until the user dismisses it; a tap opens the conversation. */
    private fun notifySent(context: Context, to: String, body: String, from: String) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Texts sent automatically", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "Each text a Truly app sent for you by itself, such as a missed caller's voicemail link."
                },
            )
        }
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        val who = ContactNames.lookup(context, to) ?: to
        val open = PendingIntent.getActivity(
            context,
            to.hashCode(),
            TrulyTelephonyPlugin.launchIntent(context).putExtra(SmsStore.EXTRA_THREAD_ADDRESS, to),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val firstLine = body.lineSequence().firstOrNull().orEmpty()
        val notice = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle("Text sent automatically")
            .setContentText("$from texted $who: $firstLine")
            .setStyle(NotificationCompat.BigTextStyle().bigText("$from texted $who:\n$body"))
            .setContentIntent(open)
            // The user dismisses it: no timeout, no auto-cancel on tap.
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .build()
        try {
            NotificationManagerCompat.from(context).notify("auto_sent", (to + System.currentTimeMillis()).hashCode(), notice)
        } catch (e: SecurityException) {
            Log.w(TAG, "notify: $e")
        }
    }

    /**
     * The bar every Truly app shows until dismissed: a row in this app's
     * own truly_notices provider (no compile-time tie to truly_notices: an
     * app without it simply has no provider, and the text still shows in
     * the conversation and the notification).
     */
    private fun notice(context: Context, to: String, body: String, from: String, at: Long) {
        val who = ContactNames.lookup(context, to) ?: to
        val firstLine = body.lineSequence().firstOrNull().orEmpty()
        try {
            context.contentResolver.insert(
                Uri.parse("content://${context.packageName}.trulynotices/notices"),
                ContentValues().apply {
                    put("text", "$from texted $who automatically: $firstLine")
                    put("from_app", from)
                    put("at", at)
                },
            )
        } catch (e: Exception) {
            Log.w(TAG, "notice: $e")
        }
    }

    private fun appName(context: Context): String = try {
        context.packageManager.getApplicationLabel(context.applicationInfo).toString()
    } catch (e: Exception) {
        "Truly Suite"
    }
}
