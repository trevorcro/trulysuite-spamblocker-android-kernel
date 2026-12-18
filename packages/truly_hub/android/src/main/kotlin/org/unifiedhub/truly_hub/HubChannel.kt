package org.unifiedhub.truly_hub

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel

/**
 * Other apps' chats for the Hub (services/hub.dart); HubStore.kt does the
 * work.
 *
 *   `trustedmutuals/hub` (methods):
 *     hasAccess -> whether notification access is granted
 *     openAccessSettings -> Android's Notification access screen
 *     conversations -> [{key, package, app, title, group, lastAt, snippet, unread, canReply,
 *       avatar (its picture's file from its own app's notifications, or null)}]
 *     messages(key) -> [{id, sender, text, at, mine}], oldest first
 *     reply(key, text) -> "ok" | "noReply" | "failed"
 *     markRead(key), delete(key)
 *     open(key, text?) -> "chat" | "chatText" | "app" | "failed" (HubStore.open)
 *     share(key, paths, mimes, text?) -> bool: files to the chat's app
 *     installed(packages) -> the ones installed on this phone
 *   `trustedmutuals/hub/events` (events): {kind: message|read|deleted|avatar, key}
 */
class HubChannel(private val activity: Activity) {
    companion object {
        /**
         * Dart's listener, kept for the process: All In One's windows make
         * this channel again with each window, and Dart listens only once.
         */
        private var sink: EventChannel.EventSink? = null

        const val CHANNEL = "trustedmutuals/hub"
        const val EVENTS = "trustedmutuals/hub/events"
    }

    private val onEvent: (Map<String, Any?>) -> Unit = { sink?.success(it) }

    fun register(messenger: BinaryMessenger) {
        MethodChannel(messenger, CHANNEL).setMethodCallHandler(::handle)
        EventChannel(messenger, EVENTS).setStreamHandler(object : EventChannel.StreamHandler {
            override fun onListen(arguments: Any?, events: EventChannel.EventSink) {
                sink = events
                HubStore.listen(onEvent)
            }

            override fun onCancel(arguments: Any?) {
                HubStore.unlisten(onEvent)
                sink = null
            }
        })
    }

    private fun hasAccess(): Boolean =
        NotificationManagerCompat.getEnabledListenerPackages(activity).contains(activity.packageName)

    private fun handle(call: MethodCall, result: MethodChannel.Result) {
        val key = call.argument<String>("key") ?: ""
        when (call.method) {
            "hasAccess" -> result.success(hasAccess())
            "openAccessSettings" -> {
                val component = org.unifiedhub.truly_notification_access.TrulyNotificationListener.component(activity).flattenToString()
                val detail = Intent("android.settings.NOTIFICATION_LISTENER_DETAIL_SETTINGS")
                    .putExtra("android.provider.extra.NOTIFICATION_LISTENER_COMPONENT_NAME", component)
                try {
                    activity.startActivity(detail)
                } catch (e: Exception) {
                    try {
                        activity.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                    } catch (e: Exception) {
                        result.success(false)
                        return
                    }
                }
                result.success(true)
            }
            "conversations" -> background(result) { HubStore.conversations(activity) }
            "messages" -> background(result) { HubStore.messages(activity, key) }
            "search" -> background(result) { HubStore.search(activity, call.argument<String>("text") ?: "") }
            // "Contains AND" (the user asked, 2026-10-14): each term's chats.
            "searchTerms" -> background(result) {
                call.argument<List<String>>("terms").orEmpty().distinct().associateWith { HubStore.search(activity, it) }
            }
            "reply" -> background(result) { HubStore.reply(activity, key, call.argument<String>("text") ?: "") }
            // Clear notifications (2026-11-01): {enabled, apps: {package: "read" | "now"}}.
            "clearRules" -> result.success(HubClearing.get(activity))
            "setClearRules" -> {
                HubClearing.set(
                    activity,
                    call.argument<Boolean>("enabled") ?: false,
                    call.argument<Map<String, String?>>("apps").orEmpty(),
                )
                result.success(true)
            }
            "markRead" -> background(result) {
                HubStore.markRead(activity, key)
                true
            }
            "open" -> result.success(
                try {
                    HubStore.open(activity, key, call.argument<String>("text"))
                } catch (e: Exception) {
                    "failed"
                },
            )
            "share" -> background(result) {
                HubStore.share(
                    activity,
                    key,
                    call.argument<List<String>>("paths").orEmpty(),
                    call.argument<List<String>>("mimes").orEmpty(),
                    call.argument<String>("text"),
                )
            }
            "delete" -> background(result) {
                HubStore.delete(activity, key)
                true
            }
            "smsApp" -> result.success(android.provider.Telephony.Sms.getDefaultSmsPackage(activity))
            // The phone's default phone app, and an app's icon as a PNG
            // (the user asked, 2026-12-08: calls carry the phone app's own
            // icon in the Hub).
            "phoneApp" -> result.success(
                try {
                    activity.getSystemService(android.telecom.TelecomManager::class.java)?.defaultDialerPackage
                } catch (e: Exception) {
                    null
                },
            )
            "appIcon" -> {
                val pkg = call.argument<String>("package").orEmpty()
                background(result) { appIconPng(pkg) }
            }
            "installed" -> {
                val pm = activity.packageManager
                result.success(
                    call.argument<List<String>>("packages").orEmpty().filter {
                        try {
                            pm.getPackageInfo(it, 0)
                            true
                        } catch (e: Exception) {
                            false
                        }
                    },
                )
            }
            else -> result.notImplemented()
        }
    }

    /** [pkg]'s launcher icon drawn at 144 px, as PNG bytes; null when it is not installed. */
    private fun appIconPng(pkg: String): ByteArray? {
        if (pkg.isEmpty()) return null
        return try {
            val icon = activity.packageManager.getApplicationIcon(pkg)
            val px = 144
            val bitmap = android.graphics.Bitmap.createBitmap(px, px, android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bitmap)
            icon.setBounds(0, 0, px, px)
            icon.draw(canvas)
            val out = java.io.ByteArrayOutputStream()
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
            bitmap.recycle()
            out.toByteArray()
        } catch (e: Exception) {
            null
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
}
