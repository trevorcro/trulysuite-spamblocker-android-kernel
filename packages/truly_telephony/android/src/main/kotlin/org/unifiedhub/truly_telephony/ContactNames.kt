package org.unifiedhub.truly_telephony

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.provider.ContactsContract

/**
 * A number's name in the phone's contacts, or null. Needs READ_CONTACTS.
 * Synchronized: the SMS and call-log readers run on threads of their own.
 *
 * A number with no name is remembered too (the user asked, 2026-10-23:
 * the SMS app was slow, every unknown number, spam, businesses, short
 * codes, looked up again on each read of the conversations). The whole
 * cache is forgotten when the phone's contacts change (a ContentObserver,
 * registered once), so a number saved later gets its name.
 */
object ContactNames {
    private val cache = HashMap<String, String?>()
    private var watching = false

    @Synchronized
    fun lookup(context: Context, number: String?): String? {
        if (number.isNullOrBlank()) return null
        watch(context)
        if (cache.containsKey(number)) return cache[number]
        var looked = false
        val name = try {
            context.contentResolver.query(
                Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number)),
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use {
                looked = true
                if (it.moveToFirst()) it.getString(0) else null
            }
        } catch (e: Exception) {
            null // Contacts not granted, or a number the lookup will not take.
        }
        // A name, or a lookup that ran and found none; not a failed one
        // (no permission yet), which is tried again next time.
        if (name != null || looked) cache[number] = name
        return name
    }

    @Synchronized
    private fun forget() = cache.clear()

    /** Forget every name when the contacts change; once per process. */
    private fun watch(context: Context) {
        if (watching) return
        watching = true
        try {
            context.applicationContext.contentResolver.registerContentObserver(
                ContactsContract.Contacts.CONTENT_URI,
                true,
                object : ContentObserver(null) {
                    override fun onChange(selfChange: Boolean) = forget()
                },
            )
        } catch (e: Exception) {
            // Not watched: names stay as first found until the app restarts.
        }
    }
}
