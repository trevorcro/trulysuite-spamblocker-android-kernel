package com.trulysuite.truly_unseen_notifications

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.MethodChannel

/**
 * The app's own notifications that badge it, for the "You missed these"
 * window (the user, 2026-11-22: "If there is a badge when truly locate is
 * opened there should be a modal window to ensure it is seen"):
 *
 *   trulysuite/unseen_notifications
 *     unseen()                    -> [{id, tag, title, text, when, actions}],
 *                                    newest first; [] while the phone is
 *                                    locked (a screen over the lock screen is
 *                                    not the person looking)
 *     dismiss({items: [{id, tag}]})  takes those off the shade (the badge goes)
 *     act({id, tag, action})      -> fires that notification's own button
 *                                    (its index in actions), then takes it off;
 *                                    false when it is gone or would not go
 */
class TrulyUnseenNotificationsPlugin : FlutterPlugin {
    companion object {
        const val CHANNEL = "trulysuite/unseen_notifications"
    }

    private var channel: MethodChannel? = null

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        val context = binding.applicationContext
        channel = MethodChannel(binding.binaryMessenger, CHANNEL).apply {
            setMethodCallHandler { call, result ->
                when (call.method) {
                    "unseen" -> result.success(if (Looking.now(context)) unseen(context) else emptyList())
                    "dismiss" -> {
                        val items = call.argument<List<Map<String, Any?>>>("items").orEmpty()
                        result.success(dismiss(context, items))
                    }
                    "act" -> result.success(
                        act(
                            context,
                            (call.argument<Number>("id") ?: 0).toInt(),
                            call.argument<String>("tag"),
                            (call.argument<Number>("action") ?: -1).toInt(),
                        ),
                    )
                    else -> result.notImplemented()
                }
            }
        }
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel?.setMethodCallHandler(null)
        channel = null
    }

    private fun unseen(context: Context): List<Map<String, Any?>> =
        SeenNotifications.unseen(context).map { n ->
            val extras = n.notification.extras
            val big = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
            mapOf(
                "id" to n.id,
                "tag" to n.tag,
                "title" to (extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""),
                "text" to (big ?: extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""),
                "when" to n.postTime,
                // A button that wants typing (Reply) is left out ("", kept so
                // the others keep their index): the window has no box for it.
                "actions" to n.notification.actions.orEmpty().map {
                    if (it.remoteInputs.isNullOrEmpty()) it.title?.toString() ?: "" else ""
                },
            )
        }

    private fun dismiss(context: Context, items: List<Map<String, Any?>>): Int {
        val wanted = items.map { ((it["id"] as? Number)?.toInt() ?: 0) to (it["tag"] as? String) }.toSet()
        if (wanted.isEmpty()) return 0
        return SeenNotifications.cancelWhere(context) { (it.id to it.tag) in wanted }
    }

    private fun act(context: Context, id: Int, tag: String?, action: Int): Boolean {
        val n = SeenNotifications.up(context).firstOrNull { it.id == id && it.tag == tag } ?: return false
        val intent = n.notification.actions?.getOrNull(action)?.actionIntent ?: return false
        return try {
            intent.send()
            context.getSystemService(NotificationManager::class.java)?.cancel(tag, id)
            true
        } catch (e: PendingIntent.CanceledException) {
            false
        }
    }
}
