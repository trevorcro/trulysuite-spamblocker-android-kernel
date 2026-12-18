package com.trulysuite.spamblocker

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.ContactsContract
import android.telecom.Call
import android.telecom.TelecomManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.File

/**
 * Caller ID (the user asked, 2026-10-21): who is calling, worked out in the
 * call-screening service ([StraightToVoicemail]) while the call is about
 * to ring, from what the phone has:
 *
 * 1. **Contacts**: the phone app names them already, so no notice;
 * 2. the **carrier's caller name**, when the network sends one
 *    (Call.Details.getCallerDisplayName).
 *
 * Each source after Contacts is a [Source] in [SOURCES], tried in order
 * within the screening's few seconds; another (one asking a server, say)
 * goes on the list without changing the rest.
 *
 * A caller not in Contacts who has a name, or whom a spam rule matched
 * but let ring, gets a heads-up notice while it rings ("Calgary Dental,
 * carrier caller ID" / "Likely spam: reported as spam"), gone when the
 * call is missed or after a minute. The name stays with the call in the
 * on-phone record (and the Blocked & silenced list), for the voicemail
 * cards, and the latest is written to [LAST_FILE] for another app (Truly
 * Phone's call screen, later) to read. No overlay over another app's call
 * screen: Android keeps that to the phone app.
 */
object CallerId {
    private const val TAG = "CallerId"
    private const val PREFS = "voicemail_caller_id"
    private const val CHANNEL = "caller_id"
    const val LAST_FILE = "caller_id_last.json"
    private const val SHOW_FOR_MS = 60_000L

    /** Who a caller is, and where that came from. */
    data class Found(val name: String, val source: String)

    /** One place a caller's name can come from, after Contacts. */
    interface Source {
        val id: String

        /** The name for [number] ([e164]: its E.164 digits, when known), or null. */
        fun lookup(context: Context, details: Call.Details, number: String, e164: String?): Found?
    }

    /** The network's caller name (CNAM), as the carrier sends it. */
    private object Carrier : Source {
        override val id = "carrier"

        override fun lookup(context: Context, details: Call.Details, number: String, e164: String?): Found? {
            if (details.callerDisplayNamePresentation != TelecomManager.PRESENTATION_ALLOWED) return null
            val name = details.callerDisplayName?.trim().orEmpty()
            // A "name" that is only the number, or a carrier's placeholder.
            if (name.isEmpty() || name.none { it.isLetter() }) return null
            if (name.equals("unknown", true) || name.equals("wireless caller", true)) return null
            return Found(name, id)
        }
    }

    /** The sources after Contacts, best first. */
    private val SOURCES: List<Source> = listOf(Carrier)

    /** Who is calling: a contact's name ([contact]), else a source's, else nobody. */
    data class Identity(val found: Found?, val contact: Boolean) {
        val name get() = found?.name
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The settings from Dart. */
    fun configure(context: Context, settings: Map<*, *>) {
        prefs(context).edit().putBoolean("enabled", settings["enabled"] != false).apply()
    }

    fun enabled(context: Context) = prefs(context).getBoolean("enabled", true)

    /** The contact's name for [number], or null (also without the permission). */
    private fun contactName(context: Context, number: String): String? {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        return try {
            context.contentResolver.query(
                Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number)),
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null, null, null,
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        } catch (e: Exception) {
            null
        }
    }

    /** Who [number] is, from Contacts then each source; never throws. */
    fun identify(context: Context, details: Call.Details, number: String?): Identity {
        if (number == null || AutoReply.digits(number).length < 7) return Identity(null, false)
        contactName(context, number)?.let { return Identity(Found(it, "contacts"), true) }
        if (!enabled(context)) return Identity(null, false)
        val e164 = SpamFilter.e164(number, SpamFilter.country(context))
        for (source in SOURCES) {
            val found = try {
                source.lookup(context, details, number, e164)
            } catch (e: Exception) {
                Log.w(TAG, "${source.id}: $e")
                null
            }
            if (found != null) return Identity(found, false)
        }
        return Identity(null, false)
    }

    private fun sourceLabel(source: String) = when (source) {
        "carrier" -> "carrier caller ID"
        else -> source
    }

    /**
     * The heads-up notice while [number] rings: its name (and where it came
     * from), and [spamReason] when a spam rule matched but let it ring.
     */
    fun ringing(context: Context, number: String, identity: Identity, spamReason: String?) {
        if (identity.contact || !enabled(context)) return
        val found = identity.found
        if (found == null && spamReason == null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        channel(context)
        val shown = found?.let { "${it.name}, ${sourceLabel(it.source)}" } ?: number
        val text = listOfNotNull(
            if (found != null) number else null,
            spamReason?.let { "Likely spam: ${it.replaceFirstChar { c -> c.lowercase() }}" },
        ).joinToString(" · ").ifEmpty { "Calling you" }
        val notice = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(shown)
            .setContentText(text)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setTimeoutAfter(SHOW_FOR_MS)
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(id(number), notice)
        } catch (e: SecurityException) {
            Log.w(TAG, "notify: $e")
        }
    }

    /** The ringing notice taken away (the call was missed). */
    fun ended(context: Context, number: String?) {
        if (number == null || AutoReply.digits(number).isEmpty()) return
        NotificationManagerCompat.from(context).cancel(id(number))
    }

    private fun id(number: String) = AutoReply.digits(number).hashCode() xor 0x5a17

    private fun channel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Caller ID", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Who is calling, while the phone rings"
                setSound(null, null)
            },
        )
    }

    /** The latest caller worked out, for another app to read. */
    fun writeLast(context: Context, number: String?, identity: Identity, spamReason: String?, at: Long) {
        try {
            val json = JSONObject().apply {
                put("number", number ?: "")
                put("name", identity.name ?: "")
                put("source", identity.found?.source ?: "")
                put("spam", spamReason ?: "")
                put("at", at)
            }
            val file = File(context.applicationContext.filesDir, LAST_FILE)
            val part = File(file.path + ".part")
            part.writeText(json.toString())
            part.renameTo(file)
        } catch (e: Exception) {
            Log.w(TAG, "last: $e")
        }
    }
}
