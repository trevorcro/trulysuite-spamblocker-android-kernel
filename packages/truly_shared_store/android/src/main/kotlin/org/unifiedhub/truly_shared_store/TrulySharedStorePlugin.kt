package org.unifiedhub.truly_shared_store

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Handler
import android.os.Looper
import android.os.Process
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.MethodChannel
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Small records shared by every Truly app on the phone (the user asked,
 * 2026-11-19: "Share palettes across the apps"), generalised from
 * truly_hide_block's rule sharing: named spaces ("contact_palettes", ...)
 * of keyed values (JSON text; null once removed, kept as a tombstone so
 * the removal travels too), each with when it was changed.
 *
 * Each app keeps its own copy (its private preferences) and, through
 * [TrulySharedStoreProvider], hands a change to every installed sibling at
 * once ([write]) and takes theirs whenever it reads ([pull]). The newest
 * change wins, so the last one made anywhere is the one every app shows.
 *
 * No permission (the user, 2026-10-29: "NO SHARED PERMISSIONS"): the
 * provider itself refuses any app not signed with our key ([isOurs]), and
 * nothing is handed to or taken from one either.
 */
object TrulySharedStore {
    private const val PREFS = "truly_shared_store"

    /** Our apps that may share records (the manifest's queries list them too). */
    val SIBLINGS = listOf(
        "com.trulysuite.sms", "com.trulysuite.spamblocker", "com.trulysuite.phone",
        "com.trulysuite.hub", "com.trulysuite.contacts", "com.trulysuite.friends",
        "com.trulysuite.camera", "com.trulysuite.cameralegacy", "com.trulysuite.photos", "com.trulysuite.files",
        "com.trulysuite.homescreen", "com.trulysuite.locate", "com.trulysuite.mediaeditor",
        "com.trulysuite.mediaplayer", "com.trulysuite.narcolepsy", "com.trulysuite.pocket",
        "com.trulysuite.remotecontrol", "com.trulysuite.screencapture", "com.trulysuite.soundrecorder",
        "com.trulysuite.email", "com.trulysuite.notes", "com.trulysuite.cloudtext",
        "com.trulysuite.cloudfiles",
    )

    val COLUMNS = arrayOf("key", "value", "at")

    /** Whether the app calling this provider is signed with this app's key. */
    fun callerIsOurs(context: Context): Boolean =
        context.packageManager.checkSignatures(Process.myUid(), Binder.getCallingUid()) ==
            PackageManager.SIGNATURE_MATCH

    /**
     * Whether [sibling]'s store is there and really ours: whichever app
     * answers at its address is signed with this app's key.
     */
    private fun isOurs(context: Context, sibling: String): Boolean {
        val packages = context.packageManager
        val answers = packages.resolveContentProvider("$sibling.sharedstore", 0) ?: return false
        return packages.checkSignatures(context.packageName, answers.packageName) ==
            PackageManager.SIGNATURE_MATCH
    }

    private val work = Executors.newSingleThreadExecutor()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun uri(app: String, space: String): Uri = Uri.parse("content://$app.sharedstore/$space")

    /** [space]'s records as kept here: key to {"v": text or absent, "at"}. */
    @Synchronized
    fun records(context: Context, space: String): JSONObject = try {
        JSONObject(prefs(context).getString(space, "{}") ?: "{}")
    } catch (e: Exception) {
        JSONObject()
    }

    /**
     * One record taken in (this app's change or a sibling's): kept when it
     * is newer than the one here. True when it was.
     */
    @Synchronized
    fun merge(context: Context, space: String, key: String, value: String?, at: Long): Boolean {
        if (key.isEmpty() || at <= 0) return false
        val all = records(context, space)
        val old = all.optJSONObject(key)
        if (old != null && old.optLong("at") >= at) return false
        all.put(key, JSONObject().apply {
            if (value != null) put("v", value)
            put("at", at)
        })
        prefs(context).edit().putString(space, all.toString()).apply()
        return true
    }

    /** This app's change: kept, then handed to every installed sibling (in the background). */
    fun write(context: Context, space: String, key: String, value: String?, at: Long) {
        if (!merge(context, space, key, value, at)) return
        val app = context.applicationContext
        work.execute {
            for (sibling in SIBLINGS) {
                if (sibling == app.packageName || !isOurs(app, sibling)) continue
                try {
                    app.contentResolver.insert(uri(sibling, space), ContentValues().apply {
                        put("key", key)
                        if (value != null) put("value", value) else putNull("value")
                        put("at", at)
                    })
                } catch (e: Exception) {
                    // An older version, which still asks for the permission of before.
                }
            }
        }
    }

    /** Every installed sibling's records of [space] taken in (newest change wins). */
    fun pull(context: Context, space: String) {
        for (sibling in SIBLINGS) {
            if (sibling == context.packageName || !isOurs(context, sibling)) continue
            try {
                context.contentResolver.query(uri(sibling, space), null, null, null, null)?.use { c ->
                    val k = c.getColumnIndex("key")
                    val v = c.getColumnIndex("value")
                    val a = c.getColumnIndex("at")
                    if (k < 0 || a < 0) return@use
                    while (c.moveToNext()) {
                        merge(
                            context, space, c.getString(k).orEmpty(),
                            if (v < 0 || c.isNull(v)) null else c.getString(v), c.getLong(a),
                        )
                    }
                }
            } catch (e: Exception) {
                // An older version, which still asks for the permission of before.
            }
        }
    }

    /** [space] as kept here, as the channel answers it: [{key, value, at}]. */
    fun list(context: Context, space: String): List<Map<String, Any?>> {
        val all = records(context, space)
        return all.keys().asSequence().mapNotNull { key ->
            val r = all.optJSONObject(key) ?: return@mapNotNull null
            mapOf("key" to key, "value" to (if (r.has("v")) r.optString("v") else null), "at" to r.optLong("at"))
        }.toList()
    }
}

/**
 * This app's records for its siblings: query a space, insert a change
 * ([TrulySharedStore]). Any app may call it; only ours are answered.
 */
class TrulySharedStoreProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        val context = context ?: return null
        if (!TrulySharedStore.callerIsOurs(context)) return null
        val space = uri.lastPathSegment ?: return null
        return MatrixCursor(TrulySharedStore.COLUMNS).apply {
            for (r in TrulySharedStore.list(context, space)) addRow(arrayOf(r["key"], r["value"], r["at"]))
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        val context = context ?: return null
        if (!TrulySharedStore.callerIsOurs(context)) return null
        val space = uri.lastPathSegment ?: return null
        if (values == null) return null
        // Taken in, never handed on: changes do not loop between apps.
        TrulySharedStore.merge(
            context, space, values.getAsString("key").orEmpty(),
            values.getAsString("value"), values.getAsLong("at") ?: 0L,
        )
        return uri
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun getType(uri: Uri): String? = null
}

/**
 * Channel `trulysuite/shared_store` (Dart: TrulySharedStore): `read`
 * {space} -> [{key, value, at}], the siblings' changes pulled in first;
 * `write` {space, key, value?, at}.
 */
class TrulySharedStorePlugin : FlutterPlugin {
    private var channel: MethodChannel? = null
    private val work = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        val context = binding.applicationContext
        channel = MethodChannel(binding.binaryMessenger, "trulysuite/shared_store").also {
            it.setMethodCallHandler { call, result ->
                val space = call.argument<String>("space").orEmpty()
                if (space.isEmpty()) {
                    result.error("space", "no space", null)
                    return@setMethodCallHandler
                }
                work.execute {
                    try {
                        val answer: Any? = when (call.method) {
                            "read" -> {
                                TrulySharedStore.pull(context, space)
                                TrulySharedStore.list(context, space)
                            }
                            "write" -> {
                                TrulySharedStore.write(
                                    context, space, call.argument<String>("key").orEmpty(),
                                    call.argument<String>("value"),
                                    (call.argument<Number>("at") ?: 0).toLong(),
                                )
                                null
                            }
                            else -> {
                                main.post { result.notImplemented() }
                                return@execute
                            }
                        }
                        main.post { result.success(answer) }
                    } catch (e: Exception) {
                        main.post { result.error("store", e.toString(), null) }
                    }
                }
            }
        }
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel?.setMethodCallHandler(null)
        channel = null
    }
}
