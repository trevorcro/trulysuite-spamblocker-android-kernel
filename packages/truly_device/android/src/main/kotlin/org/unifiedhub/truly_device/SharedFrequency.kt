package org.unifiedhub.truly_device

import android.Manifest
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import android.util.Log
import org.json.JSONObject
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel

/**
 * Frequently Contacted, shared by all our apps on the phone (the user asked,
 * 2026-10-13: Truly Suite Contacts showed nobody; lib/services/
 * shared_frequency.dart). Each app that counts keeps its own last counts,
 * as JSON (contact id to count) with when they were counted ([publish]);
 * an app asks the others for theirs ([all]) and takes each contact's
 * highest. Contact ids are the phone's own, the same in every app.
 *
 * Each app answers through [SharedFrequencyProvider], which only apps signed
 * with the same key may read: the signature permission
 * org.unifiedhub.permission.SHARED_SIGN_IN, as for the sign-in
 * and the Camera settings (truly_camera's SharedCameraSettings). Kept in
 * the app's own private preferences.
 */
object SharedFrequency {
    const val CHANNEL = "trustedmutuals/shared_frequency"
    private const val PREFS = "shared_frequency"
    private const val TAG = "SharedFrequency"

    /**
     * The apps that count, so have counts to give (lib/services/sub_app.dart
     * countsFrequency): Truly Suite, Phone and SMS, SMS and Contacts. Only
     * these are asked: asking an app that is not running starts it, and
     * the others never have anything to say.
     */
    val publishers = listOf(
        "org.unifiedhub.android",
        "org.unifiedhub.android.phone",
        "org.unifiedhub.android.sms",
        "org.unifiedhub.android.contacts",
        // The standalone apps (truly_device, 2026-10-21; STANDALONE-APPS.md).
        "com.trulysuite.hub",
        "com.trulysuite.phone",
        "com.trulysuite.sms",
        "com.trulysuite.contacts",
        // Truly One: its Truly chats and calls with each person
        // (truly_members' ChatFrequency, 2026-10-27).
        "com.trulysuite.friends",
    )

    /**
     * The Contacts apps: asked by one of these, an app also counts its call
     * and text history there and then (the user asked, 2026-10-27: Phone
     * and SMS share their call and text history with Truly Suite Contacts
     * when it asks), not only its last published counts.
     */
    val askers = setOf("com.trulysuite.contacts", "org.unifiedhub.android.contacts")

    fun register(app: Context, messenger: BinaryMessenger) {
        MethodChannel(messenger, CHANNEL).setMethodCallHandler { call, result ->
            when (call.method) {
                "publish" -> {
                    val at = (call.argument<Number>("at") ?: 0).toLong()
                    val json = call.argument<String>("json").orEmpty()
                    if (at > 0 && json.isNotEmpty()) {
                        prefs(app).edit().putLong("at", at).putString("json", json).apply()
                    }
                    result.success(null)
                }
                // Off the main thread: the apps that count ([publishers], up
                // to four, less this one) are asked, and one not running is
                // started to answer.
                "all" -> Thread {
                    val found = all(app)
                    android.os.Handler(android.os.Looper.getMainLooper()).post { result.success(found) }
                }.start()
                else -> result.notImplemented()
            }
        }
    }

    internal fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Every other app of ours' counts: {at, json, from}; empty when none has any. */
    private fun all(app: Context): List<Map<String, Any>> {
        val found = mutableListOf<Map<String, Any>>()
        for (pkg in publishers) {
            if (pkg == app.packageName) continue
            try {
                app.contentResolver.query(Uri.parse("content://$pkg.frequency"), null, null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val at = c.getLong(0)
                        val json = c.getString(1).orEmpty()
                        if (at > 0 && json.isNotEmpty()) {
                            found.add(mapOf("at" to at, "json" to json, "from" to pkg))
                        }
                    }
                }
            } catch (e: Exception) {
                // Not installed, too old to answer, or signed with another key.
                Log.d(TAG, "$pkg: ${e.javaClass.simpleName}")
            }
        }
        return found
    }
}

/**
 * Each contact's calls and texts in this app's history (call log, SMS, MMS
 * addresses), counted by contact id the way the Hub counts them
 * (truly_hub's FrequencyChannel): every number matched with PhoneLookup, a
 * person kept twice counted under both. Only what this app may read: the
 * Phone app its call log, the SMS app its texts; nothing for an app with
 * neither. Kept for [FRESH_MS], so a Contacts app asking often is cheap.
 */
object HistoryCounts {
    private const val FRESH_MS = 5 * 60 * 1000L

    fun of(context: Context): Map<String, Long> {
        // Each only with its role as well as its permission (DefaultRoles;
        // Google Play, 2026-10-29).
        val callLog = allowed(context, Manifest.permission.READ_CALL_LOG) && DefaultRoles.isPhoneApp(context)
        val sms = allowed(context, Manifest.permission.READ_SMS) && DefaultRoles.isSmsApp(context)
        if (!callLog && !sms) return emptyMap()
        val prefs = SharedFrequency.prefs(context)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong("historyAt", 0) < FRESH_MS) {
            return parse(prefs.getString("historyJson", null))
        }
        val resolver = context.contentResolver
        val numbers = HashMap<String, Long>()
        fun add(number: String?) {
            val n = number?.trim().orEmpty()
            if (n.isNotEmpty() && n != "insert-address-token") numbers[n] = (numbers[n] ?: 0) + 1
        }
        if (callLog) quietly {
            resolver.query(CallLog.Calls.CONTENT_URI, arrayOf(CallLog.Calls.NUMBER), null, null, null)
                ?.use { while (it.moveToNext()) add(it.getString(0)) }
        }
        if (sms) {
            quietly {
                resolver.query(Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms.ADDRESS), null, null, null)
                    ?.use { while (it.moveToNext()) add(it.getString(0)) }
            }
            quietly {
                resolver.query(Uri.parse("content://mms/addr"), arrayOf("address"), null, null, null)
                    ?.use { while (it.moveToNext()) add(it.getString(0)) }
            }
        }
        val counts = HashMap<String, Long>()
        for ((number, count) in numbers) {
            quietly {
                resolver.query(
                    Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number)),
                    arrayOf(ContactsContract.PhoneLookup._ID), null, null, null,
                )?.use {
                    while (it.moveToNext()) {
                        val id = it.getLong(0).toString()
                        counts[id] = (counts[id] ?: 0) + count
                    }
                }
            }
        }
        prefs.edit().putLong("historyAt", now).putString("historyJson", JSONObject(counts as Map<*, *>).toString()).apply()
        return counts
    }

    /** contact id to count, from [json]; empty when there is none. */
    fun parse(json: String?): Map<String, Long> {
        if (json.isNullOrEmpty()) return emptyMap()
        return try {
            val o = JSONObject(json)
            o.keys().asSequence().associateWith { o.optLong(it) }
        } catch (e: Exception) {
            emptyMap()
        }
    }

    private fun allowed(context: Context, permission: String) =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private inline fun quietly(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            // Not allowed to read that one: left out.
        }
    }
}

/**
 * This app's Frequently Contacted counts for our other apps (read-only;
 * [SharedFrequency]). A Contacts app ([SharedFrequency.askers]) also gets
 * this app's call and text history counted there and then
 * ([HistoryCounts]), each contact's higher count.
 */
class SharedFrequencyProvider : ContentProvider() {
    override fun onCreate() = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val cursor = MatrixCursor(arrayOf("at", "json"))
        val context = context ?: return cursor
        val prefs = SharedFrequency.prefs(context)
        var at = prefs.getLong("at", 0)
        var json = prefs.getString("json", null).orEmpty()
        if (callingPackage in SharedFrequency.askers) {
            val history = HistoryCounts.of(context)
            if (history.isNotEmpty()) {
                val merged = HashMap(HistoryCounts.parse(json))
                for ((id, n) in history) if (n > (merged[id] ?: 0)) merged[id] = n
                at = System.currentTimeMillis()
                json = JSONObject(merged as Map<*, *>).toString()
            }
        }
        if (at > 0 && json.isNotEmpty()) cursor.addRow(arrayOf<Any>(at, json))
        return cursor
    }

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
