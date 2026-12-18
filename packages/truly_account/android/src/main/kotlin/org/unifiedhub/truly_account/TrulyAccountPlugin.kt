package org.unifiedhub.truly_account

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.util.Log
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.MethodChannel

/**
 * The Truly Suite ID's native side, as a plugin (truly_account, the user
 * asked 2026-10-21):
 *
 *   trustedmutuals/shared_sign_in  One sign-in for all our apps on the
 *                                  phone (All In One's SharedSignIn.kt):
 *                                  `publish`, `clear`, `find`.
 *
 * A signed-in app keeps its account's id and key here; one not signed in
 * asks the others and signs itself in with the key, as a device of its own
 * (POST /api/device/keysignin). Each app answers through
 * [SharedSignInProvider], which only apps signed with the same key may read
 * (the signature permission org.unifiedhub.permission.SHARED_SIGN_IN).
 * Kept in the app's own private preferences, which no other app can open.
 * An app must not register both this plugin and its own copy.
 */
class TrulyAccountPlugin : FlutterPlugin {
    private var channel: MethodChannel? = null

    override fun onAttachedToEngine(engine: FlutterPlugin.FlutterPluginBinding) {
        val app = engine.applicationContext
        channel = MethodChannel(engine.binaryMessenger, CHANNEL).apply {
            setMethodCallHandler { call, result ->
                when (call.method) {
                    "publish" -> {
                        val userId = (call.argument<Number>("userId") ?: 0).toLong()
                        val userKey = call.argument<String>("userKey").orEmpty()
                        if (userId > 0 && userKey.isNotEmpty()) {
                            prefs(app).edit().putLong("userId", userId).putString("userKey", userKey).apply()
                        }
                        result.success(null)
                    }
                    "clear" -> {
                        prefs(app).edit().clear().apply()
                        result.success(null)
                    }
                    "find" -> result.success(find(app))
                    "ownerName" -> result.success(ownerName(app))
                    else -> result.notImplemented()
                }
            }
        }
    }

    override fun onDetachedFromEngine(engine: FlutterPlugin.FlutterPluginBinding) {
        channel?.setMethodCallHandler(null)
        channel = null
    }

    /**
     * The phone owner's name, from their own "Me" contact card, for Sign Up's
     * name box (the user asked, 2026-10-22). Only when this app already holds
     * READ_CONTACTS (this package asks for nothing); null without it, or when
     * the owner never filled in their own card, as is common.
     */
    private fun ownerName(app: Context): String? {
        if (app.checkSelfPermission(android.Manifest.permission.READ_CONTACTS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        return try {
            app.contentResolver.query(
                android.provider.ContactsContract.Profile.CONTENT_URI,
                arrayOf(android.provider.ContactsContract.Profile.DISPLAY_NAME),
                null, null, null,
            )?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.trim()?.takeIf { it.isNotEmpty() } else null
            }
        } catch (e: Exception) {
            Log.d(TAG, "owner name: ${e.javaClass.simpleName}")
            null
        }
    }

    /** The first other app's sign-in, or null when none of them is signed in. */
    private fun find(app: Context): Map<String, Any>? {
        for (pkg in packages) {
            if (pkg == app.packageName) continue
            try {
                app.contentResolver.query(Uri.parse("content://$pkg.signin"), null, null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val userId = c.getLong(0)
                        val userKey = c.getString(1).orEmpty()
                        if (userId > 0 && userKey.isNotEmpty()) {
                            return mapOf("userId" to userId, "userKey" to userKey, "from" to pkg)
                        }
                    }
                }
            } catch (e: Exception) {
                // Not installed, or signed with another key (refused).
                Log.d(TAG, "$pkg: ${e.javaClass.simpleName}")
            }
        }
        return null
    }

    companion object {
        const val CHANNEL = "trustedmutuals/shared_sign_in"
        private const val PREFS = "shared_sign_in"
        private const val TAG = "TrulyAccount"

        /**
         * Every app of ours, by package; each answers at "<package>.signin".
         * All In One and its sub-apps, then the standalone apps (also in
         * this package's AndroidManifest.xml <queries>).
         */
        val packages = listOf(
            "org.unifiedhub.android",
            "org.unifiedhub.android.chat",
            "org.unifiedhub.android.camera",
            "org.unifiedhub.android.contacts",
            "org.unifiedhub.android.email",
            "org.unifiedhub.android.friends",
            "org.unifiedhub.android.phone",
            "org.unifiedhub.android.sms",
            "org.unifiedhub.android.map",
            "org.unifiedhub.android.alarm",
            "org.unifiedhub.android.commandclient",
            "org.unifiedhub.android.storage",
            "com.trulysuite.spamblocker",
            "com.trulysuite.friends",
            "com.trulysuite.hub",
            "com.trulysuite.phone",
            "com.trulysuite.camera",
            "com.trulysuite.mediaplayer",
            "com.trulysuite.homescreen",
            "com.trulysuite.contacts",
            "org.unifiedhub.truly_suite_files",
            "org.unifiedhub.truly_suite_lost_phone_finder",
            "org.unifiedhub.truly_suite_friends",
        )

        internal fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }
}

/** This app's sign-in for our other apps (read-only; [TrulyAccountPlugin]). */
class SharedSignInProvider : ContentProvider() {
    override fun onCreate() = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val cursor = MatrixCursor(arrayOf("userId", "userKey"))
        val prefs = TrulyAccountPlugin.prefs(context ?: return cursor)
        val userId = prefs.getLong("userId", 0)
        val userKey = prefs.getString("userKey", null).orEmpty()
        if (userId > 0 && userKey.isNotEmpty()) cursor.addRow(arrayOf<Any>(userId, userKey))
        return cursor
    }

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
