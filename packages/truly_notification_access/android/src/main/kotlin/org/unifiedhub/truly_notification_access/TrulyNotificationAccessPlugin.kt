package org.unifiedhub.truly_notification_access

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel

/**
 * Notification access for Dart (lib/truly_notification_access.dart):
 * whether it is on, Android's page to turn it on, and each app's
 * notification count, now and as it changes.
 */
class TrulyNotificationAccessPlugin : FlutterPlugin {
    private var methods: MethodChannel? = null
    private var events: EventChannel? = null
    private var sending: ((Map<String, Int>) -> Unit)? = null
    private val main = Handler(Looper.getMainLooper())

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        val context = binding.applicationContext
        methods = MethodChannel(binding.binaryMessenger, "trulysuite/notification_access").apply {
            setMethodCallHandler { call, result ->
                when (call.method) {
                    "hasAccess" -> result.success(TrulyNotificationListener.hasAccess(context))
                    "openSettings" -> result.success(openSettings(context))
                    "counts" -> result.success(NotificationCounts.counts)
                    else -> result.notImplemented()
                }
            }
        }
        events = EventChannel(binding.binaryMessenger, "trulysuite/notification_access/counts").apply {
            setStreamHandler(object : EventChannel.StreamHandler {
                override fun onListen(arguments: Any?, sink: EventChannel.EventSink) {
                    val send: (Map<String, Int>) -> Unit = { counts -> main.post { sink.success(counts) } }
                    sending?.let { NotificationCounts.unlisten(it) }
                    sending = send
                    NotificationCounts.listen(send)
                    send(NotificationCounts.counts)
                }

                override fun onCancel(arguments: Any?) {
                    sending?.let { NotificationCounts.unlisten(it) }
                    sending = null
                }
            })
        }
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        sending?.let { NotificationCounts.unlisten(it) }
        sending = null
        methods?.setMethodCallHandler(null)
        events?.setStreamHandler(null)
    }

    /** This app's own switch where Android has one, else the list. */
    private fun openSettings(context: Context): Boolean {
        val detail = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
            .putExtra(
                Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                TrulyNotificationListener.component(context).flattenToString(),
            )
        val list = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        for (intent in if (Build.VERSION.SDK_INT >= 30) listOf(detail, list) else listOf(list)) {
            try {
                context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return true
            } catch (e: Exception) {
                // The next one.
            }
        }
        return false
    }
}
