package org.unifiedhub.truly_hide_block

import android.content.Context
import android.os.Handler
import android.os.Looper
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.MethodChannel
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Channel `trulysuite/hide_block` (Dart: TrulyHideBlock):
 *   `rules` -> every blocked or hidden person, the siblings' changes pulled
 *   in first; `set` {number, name, mode, busy}; `log` -> the records of
 *   this app and every installed sibling, newest first; `clearLog` {key?};
 *   `status` -> what each installed app of the three can enforce.
 */
class TrulyHideBlockPlugin : FlutterPlugin {
    private var channel: MethodChannel? = null
    private val work = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        val context = binding.applicationContext
        channel = MethodChannel(binding.binaryMessenger, "trulysuite/hide_block").also {
            it.setMethodCallHandler { call, result ->
                work.execute {
                    val answer: Any? = try {
                        when (call.method) {
                            "rules" -> {
                                HideBlock.pull(context)
                                HideBlock.rules(context)
                                    .filter { r -> r.optString("mode") == HideBlock.BLOCK || r.optString("mode") == HideBlock.HIDE }
                                    .map(::toMap)
                            }
                            "set" -> {
                                HideBlock.setRule(
                                    context,
                                    call.argument<String>("number").orEmpty(),
                                    call.argument<String>("name"),
                                    call.argument<String>("mode") ?: HideBlock.NONE,
                                    call.argument<Boolean>("busy") ?: false,
                                )
                                null
                            }
                            "log" -> log(context)
                            "clearLog" -> {
                                val key = call.argument<String>("key")
                                HideBlock.clearLog(context, key)
                                for (sibling in HideBlock.SIBLINGS) {
                                    if (sibling == context.packageName) continue
                                    try {
                                        context.contentResolver.delete(HideBlock.uri(sibling, "log"), key, null)
                                    } catch (e: Exception) {
                                        // Not installed.
                                    }
                                }
                                null
                            }
                            "status" -> status(context)
                            else -> NOT_IMPLEMENTED
                        }
                    } catch (e: Exception) {
                        main.post { result.error("hide_block", e.message, null) }
                        return@execute
                    }
                    main.post {
                        if (answer === NOT_IMPLEMENTED) result.notImplemented() else result.success(answer)
                    }
                }
            }
        }
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel?.setMethodCallHandler(null)
        channel = null
    }

    private fun toMap(o: JSONObject): Map<String, Any?> =
        o.keys().asSequence().associateWith { k -> o.opt(k).takeUnless { it == JSONObject.NULL } }

    /** This app's records and every installed sibling's. */
    private fun log(context: Context): List<Map<String, Any?>> {
        val out = HideBlock.log(context).map(::toMap).toMutableList()
        for (sibling in HideBlock.SIBLINGS) {
            if (sibling == context.packageName) continue
            try {
                context.contentResolver.query(HideBlock.uri(sibling, "log"), null, null, null, null)?.use { c ->
                    while (c.moveToNext()) {
                        out.add(
                            HideBlockProvider.LOG_COLUMNS.associateWith { col ->
                                val i = c.getColumnIndex(col)
                                if (i < 0) null else if (col == "at") c.getLong(i) else c.getString(i)
                            },
                        )
                    }
                }
            } catch (e: Exception) {
                // Not installed.
            }
        }
        return out
    }

    /** What this app and each installed sibling can enforce. */
    private fun status(context: Context): List<Map<String, Any?>> {
        val out = mutableListOf(HideBlock.status(context))
        for (sibling in HideBlock.SIBLINGS) {
            if (sibling == context.packageName) continue
            try {
                context.contentResolver.query(HideBlock.uri(sibling, "status"), null, null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        fun flag(n: String) = c.getInt(c.getColumnIndexOrThrow(n)) == 1
                        out.add(
                            mapOf(
                                "app" to c.getString(c.getColumnIndexOrThrow("app")),
                                "label" to c.getString(c.getColumnIndexOrThrow("label")),
                                "screening" to flag("screening"),
                                "dialer" to flag("dialer"),
                                "sms" to flag("sms"),
                            ),
                        )
                    }
                }
            } catch (e: Exception) {
                // Not installed (or an older copy without Block and Hide).
            }
        }
        return out
    }

    private companion object {
        val NOT_IMPLEMENTED = Any()
    }
}
