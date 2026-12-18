package org.unifiedhub.truly_device

import android.app.Activity
import android.content.Intent
import android.provider.ContactsContract
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel

/**
 * The phone's contacts accounts, on the `trustedmutuals/contacts` channel
 * (lib/src/services/contact_accounts.dart): All In One's MainActivity
 * handlers, moved here as they were (truly_device, the user asked
 * 2026-10-21), so every app with the phone's contacts has them.
 *
 *   accounts          -> the accounts the phone's contacts live in, most used first
 *   openEditor        -> the phone's own contact editor, prefilled
 *
 * Reads only (the user asked, 2026-11-01: "Change the truly_contacts
 * package to be read only — and anything that needs write permission
 * should be done in a different package"): copying, deleting and marking
 * contacts moved to truly_contacts_write's ContactsWriteChannel.kt, the one
 * package declaring WRITE_CONTACTS.
 */
class ContactsChannel(private val activity: Activity) {
    companion object {
        const val CHANNEL = "trustedmutuals/contacts"

        /**
         * Truly Suite Cloud's account type (All In One's CloudContacts.kt):
         * listed when the phone has the account, whichever app of ours made
         * it. The account itself stays in All In One for now.
         */
        const val CLOUD_ACCOUNT_TYPE = "org.unifiedhub.cloud"

        /**
         * The data row each contact's UnifiedHubFrequency is kept in (value
         * in DATA1): read by truly_hub's FrequencyChannel.kt, written by
         * truly_contacts_write's ContactsWriteChannel.kt, so both name it
         * from here.
         */
        const val FREQUENCY_MIME = "vnd.android.cursor.item/vnd.trustedmutuals.unifiedhubfrequency"
    }

    fun register(messenger: BinaryMessenger) {
        MethodChannel(messenger, CHANNEL).setMethodCallHandler { call, result ->
            when (call.method) {
                "accounts" -> contactAccounts(result)
                "openEditor" -> openContactEditor(call, result)
                else -> result.notImplemented()
            }
        }
    }
    /**
     * The accounts this phone's contacts actually live in, most used first.
     *
     * Android refuses to write a contact with no account — "Cannot add
     * contacts to local or SIM accounts when default account is set to
     * cloud" — and throws that from a background thread, where nothing in
     * Dart can catch it. Picking a real account up front is what avoids it.
     */
    private fun contactAccounts(result: MethodChannel.Result) {
        val counts = LinkedHashMap<Pair<String, String>, Int>()
        try {
            activity.contentResolver.query(
                ContactsContract.RawContacts.CONTENT_URI,
                arrayOf(
                    ContactsContract.RawContacts.ACCOUNT_TYPE,
                    ContactsContract.RawContacts.ACCOUNT_NAME,
                ),
                null,
                null,
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val type = cursor.getString(0) ?: continue
                    val name = cursor.getString(1) ?: continue
                    if (type.isEmpty() || name.isEmpty()) continue
                    val key = Pair(type, name)
                    counts[key] = (counts[key] ?: 0) + 1
                }
            }
        } catch (e: SecurityException) {
            // Contacts not granted yet: answer empty rather than fail.
        } catch (e: Exception) {
            // A provider that will not answer is the same as no accounts.
        }

        // Truly Suite Cloud listed even while it holds no contacts yet.
        try {
            for (a in android.accounts.AccountManager.get(activity).getAccountsByType(CLOUD_ACCOUNT_TYPE)) {
                counts.putIfAbsent(Pair(a.type, a.name), 0)
            }
        } catch (e: Exception) {
            // No account manager answer: the rows alone.
        }

        val sorted = counts.entries
            .sortedByDescending { it.value }
            .map { mapOf("type" to it.key.first, "name" to it.key.second) }
        result.success(sorted)
    }

    /**
     * Hands the details to the system contacts editor, prefilled, for the
     * user to save. The fallback for when there is no account to write into:
     * it needs no permission of ours and cannot fail in the provider.
     */
    private fun openContactEditor(call: MethodCall, result: MethodChannel.Result) {
        val intent = Intent(ContactsContract.Intents.Insert.ACTION).apply {
            type = ContactsContract.RawContacts.CONTENT_TYPE
            call.argument<String>("name")?.let {
                putExtra(ContactsContract.Intents.Insert.NAME, it)
            }
            call.argument<String>("phone")?.let {
                putExtra(ContactsContract.Intents.Insert.PHONE, it)
            }
            call.argument<String>("email")?.let {
                putExtra(ContactsContract.Intents.Insert.EMAIL, it)
            }
        }
        try {
            activity.startActivity(intent)
            result.success(true)
        } catch (e: Exception) {
            result.success(false)
        }
    }
}
