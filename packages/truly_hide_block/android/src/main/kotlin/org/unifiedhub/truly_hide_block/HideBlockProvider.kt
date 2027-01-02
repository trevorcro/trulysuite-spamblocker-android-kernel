package org.unifiedhub.truly_hide_block

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri

/**
 * This app's Block and Hide for its siblings (Truly Suite SMS, Spam Shield +
 * Voicemail, Truly Suite Phone), guarded by the signature permission
 * com.trulysuite.permission.HIDE_BLOCK: only apps signed with our release
 * key may read or write (the manifest).
 *
 * - `rules`: query every rule; insert one (a sibling's change, merged,
 *   newest wins; never pushed on, so changes do not loop).
 * - `log`: query this app's records; delete them (selection: a number's
 *   ten-digit key, or none for all).
 * - `status`: one row, what this app can enforce now.
 */
class HideBlockProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        val context = context ?: return null
        return when (uri.lastPathSegment) {
            "rules" -> MatrixCursor(HideBlock.RULE_COLUMNS).apply {
                for (r in HideBlock.rules(context)) {
                    addRow(
                        arrayOf<Any?>(
                            r.optString("key"), r.optString("number"), r.optString("name"),
                            r.optString("mode"), if (r.optBoolean("busy")) 1 else 0,
                            r.optLong("updatedAt"), r.optLong("busySentAt"),
                        ),
                    )
                }
            }
            "log" -> MatrixCursor(LOG_COLUMNS).apply {
                for (o in HideBlock.log(context)) {
                    addRow(
                        arrayOf<Any?>(
                            o.optString("id"), o.optString("kind"), o.optString("mode"),
                            o.optString("number"), o.optString("name"), o.optString("body"),
                            o.optLong("at"), o.optString("app"),
                        ),
                    )
                }
            }
            "status" -> MatrixCursor(STATUS_COLUMNS).apply {
                val s = HideBlock.status(context)
                addRow(
                    arrayOf<Any?>(
                        s["app"], s["label"],
                        if (s["screening"] == true) 1 else 0,
                        if (s["dialer"] == true) 1 else 0,
                        if (s["sms"] == true) 1 else 0,
                    ),
                )
            }
            else -> null
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        val context = context ?: return null
        if (uri.lastPathSegment != "rules" || values == null) return null
        HideBlock.merge(context, HideBlock.valuesToJson(values))
        return uri
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        val context = context ?: return 0
        if (uri.lastPathSegment != "log") return 0
        return HideBlock.clearLog(context, selection?.takeIf { it.isNotBlank() })
    }

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun getType(uri: Uri): String? = null

    companion object {
        val LOG_COLUMNS = arrayOf("id", "kind", "mode", "number", "name", "body", "at", "app")
        val STATUS_COLUMNS = arrayOf("app", "label", "screening", "dialer", "sms")
    }
}
