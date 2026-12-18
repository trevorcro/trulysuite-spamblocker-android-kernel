package org.unifiedhub.truly_hub

import android.app.Activity
import android.content.ContentResolver
import android.net.Uri
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import org.unifiedhub.truly_device.ContactsChannel
import org.unifiedhub.truly_device.DefaultRoles
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel

/**
 * How much the phone talks with each contact, for the UnifiedHubFrequency
 * each contact carries (services/hub_frequency.dart). Counts are read here,
 * where the phone keeps them; which contact they belong to is worked out in
 * Dart, which knows how numbers are normalised and the Truly
 * chats.
 *
 *   `trustedmutuals/frequency`:
 *     counts -> {"contacts": {contactId: count}, "numbers": {raw number: count},
 *                "names": {name: count}}
 *        calls (in and out), texts and picture messages (sent and
 *        received) by number, put with their contacts here by PhoneLookup
 *        ("numbers" holds those it found no contact for); the Hub's app
 *        chats (WhatsApp...) by name: a one-to-one chat's title, a group
 *        member's name. A source the app may not read is left out.
 *     read -> {contactId: count}: what each contact carries now
 *
 * The number is kept in each contact as a data row of its own MIME type
 * ([MIME], value in DATA1). Read here only (the user asked, 2026-11-01:
 * packages by permission, and truly_hub holds no WRITE_CONTACTS): writing
 * it is truly_contacts_write's ContactsWriteChannel.kt "writeFrequency",
 * for an app that depends on that package; without it the counts are kept
 * in the app's own storage.
 */
class FrequencyChannel(
    private val activity: Activity,
    /** Asks for the call log and texts, telling whether the question was settled (the plugin's [Permissions]). */
    private val ask: ((Array<String>, (Boolean) -> Unit) -> Unit)? = null,
) {
    companion object {
        const val CHANNEL = "trustedmutuals/frequency"
        const val MIME = ContactsChannel.FREQUENCY_MIME

        /** A chat title that is a phone number: digits, a plus and the usual separators. */
        private val PHONE_LIKE = Regex("^\\+?[0-9 ().\\-]+$")
    }

    fun register(messenger: BinaryMessenger) {
        MethodChannel(messenger, CHANNEL).setMethodCallHandler { call, result ->
            when (call.method) {
                "counts" -> background(result) { counts() }
                // Truly Suite Contacts, which is no default app, asks for the
                // call log and texts it counts (the user asked, 2026-10-13).
                // Only what this build declares is asked for; true when both
                // are allowed, null when the question never reached the user
                // (another request was on screen), so Dart asks again later.
                "askHistory" -> {
                    // Each asked for only by the app holding its role
                    // (DefaultRoles; Google Play, 2026-10-29): Contacts,
                    // which is neither, asks for nothing.
                    val history = listOfNotNull(
                        android.Manifest.permission.READ_CALL_LOG.takeIf { DefaultRoles.isPhoneApp(activity) },
                        android.Manifest.permission.READ_SMS.takeIf { DefaultRoles.isSmsApp(activity) },
                    ).toTypedArray()
                    if (history.isEmpty()) {
                        result.success(false)
                        return@setMethodCallHandler
                    }
                    fun allowed() = history.all {
                        androidx.core.content.ContextCompat.checkSelfPermission(activity, it) ==
                            android.content.pm.PackageManager.PERMISSION_GRANTED
                    }
                    val asker = ask
                    if (asker == null) {
                        result.success(allowed())
                    } else {
                        asker(history) { settled ->
                            result.success(if (settled) allowed() else null)
                        }
                    }
                }
                "read" -> background(result) { read() }
                else -> result.notImplemented()
            }
        }
    }

    private fun background(result: MethodChannel.Result, block: () -> Any?) {
        Thread {
            val answer = try {
                block()
            } catch (e: Exception) {
                null
            }
            activity.runOnUiThread { result.success(answer) }
        }.start()
    }

    private val resolver: ContentResolver get() = activity.contentResolver

    // ------------------------------------------------------------ counting

    private fun counts(): Map<String, Any?> {
        val numbers = HashMap<String, Long>()
        fun add(number: String?, by: Long = 1) {
            val n = number?.trim().orEmpty()
            if (n.isNotEmpty() && n != "insert-address-token") numbers[n] = (numbers[n] ?: 0) + by
        }
        // Calls, both ways (and missed ones: they are contact too); only as
        // the default phone app, texts only as the default SMS app.
        val phoneApp = DefaultRoles.isPhoneApp(activity)
        val smsApp = DefaultRoles.isSmsApp(activity)
        if (phoneApp) quietly {
            resolver.query(CallLog.Calls.CONTENT_URI, arrayOf(CallLog.Calls.NUMBER), null, null, null)
                ?.use { while (it.moveToNext()) add(it.getString(0)) }
        }
        // Texts, both ways.
        if (smsApp) quietly {
            resolver.query(Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms.ADDRESS), null, null, null)
                ?.use { while (it.moveToNext()) add(it.getString(0)) }
        }
        // Picture and group messages: everyone on each, sender and recipients.
        if (smsApp) quietly {
            resolver.query(Uri.parse("content://mms/addr"), arrayOf("address"), null, null, null)
                ?.use { while (it.moveToNext()) add(it.getString(0)) }
        }
        // The Hub's app chats (WhatsApp, Signal...): one-to-one chats by
        // their title, groups by each member's name. A "name" that is a
        // number (someone the app has not saved) is counted as a number.
        val names = HashMap<String, Long>()
        quietly {
            for ((name, count) in HubStore.countsByName(activity)) {
                if (PHONE_LIKE.matches(name) && name.count { it.isDigit() } >= 5) {
                    add(name, count)
                } else {
                    names[name] = (names[name] ?: 0) + count
                }
            }
        }
        // Each number's contacts, found the way the SMS and Phone screens
        // find the name they show (PhoneLookup, which matches a number
        // however it is written: with or without the country code, spaces,
        // dashes). Matching exactly in Dart instead left out many of the
        // people those screens name. What it cannot place goes back as a
        // number, for Dart to try.
        val contacts = HashMap<String, Long>()
        val unplaced = HashMap<String, Long>()
        for ((number, count) in numbers) {
            val ids = contactIdsFor(number)
            if (ids.isEmpty()) {
                unplaced[number] = count
            } else {
                // Everyone saved with that number: a person kept twice (in
                // two accounts not joined up) is shown under both names.
                for (id in ids) contacts[id] = (contacts[id] ?: 0) + count
            }
        }
        return mapOf("contacts" to contacts, "numbers" to unplaced, "names" to names)
    }

    /** The ids of the contacts saved with [number]; none when there are none. */
    private fun contactIdsFor(number: String): Set<String> {
        val ids = HashSet<String>()
        quietly {
            resolver.query(
                Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number)),
                arrayOf(ContactsContract.PhoneLookup._ID),
                null,
                null,
                null,
            )?.use { while (it.moveToNext()) ids.add(it.getLong(0).toString()) }
        }
        return ids
    }

    private inline fun quietly(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            // Not allowed to read that one (no permission): left out.
        }
    }

    // ------------------------------------------------------ in the contact

    /** contactId -> the UnifiedHubFrequency it carries now. */
    private fun read(): Map<String, Long> {
        val found = HashMap<String, Long>()
        resolver.query(
            ContactsContract.Data.CONTENT_URI,
            arrayOf(ContactsContract.Data.CONTACT_ID, ContactsContract.Data.DATA1),
            "${ContactsContract.Data.MIMETYPE} = ?",
            arrayOf(MIME),
            null,
        )?.use {
            while (it.moveToNext()) {
                val value = it.getString(1)?.toLongOrNull() ?: continue
                found[it.getLong(0).toString()] = value
            }
        }
        return found
    }
}
