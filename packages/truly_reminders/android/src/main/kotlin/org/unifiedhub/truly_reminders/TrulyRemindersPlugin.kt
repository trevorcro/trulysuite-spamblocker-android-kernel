package org.unifiedhub.truly_reminders

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.PluginRegistry
import java.util.concurrent.Executors

/**
 * Reminders' Android side as a plugin of its own (the user asked,
 * 2026-10-21: packages/truly_reminders, used by the standalone apps and,
 * later, All In One). A reminder notification that opened or brought back
 * the app is handed to Reminders.opened (Dart hears it as `reminderEvent`,
 * or later through `reminderEvents`).
 *
 * The alarm clock (AlarmChannel, AlarmClock, the ringing and its screen)
 * left for truly_alarms on 2026-10-26 (the user asked: Google Play allows
 * USE_EXACT_ALARM and USE_FULL_SCREEN_INTENT only in alarm and clock apps,
 * and the Hub, SMS and Spam Blocker apps take reminders through truly_hub).
 * It keeps `trustedmutuals/alarms`; reminders have their own channel,
 * [CHANNEL], since two plugins cannot answer one channel name:
 *
 * `reminders` {items: [{key, at, title, body, action}]} replaces the set of
 * reminder notifications; `reminderEvents` → what was done on them while
 * the app was closed ({key, event, at}, oldest first), clearing it. While
 * the app runs, each event also comes at once as `reminderEvent`, called
 * on Dart here.
 */
class TrulyRemindersPlugin :
    FlutterPlugin,
    ActivityAware,
    PluginRegistry.NewIntentListener {

    companion object {
        const val CHANNEL = "trustedmutuals/reminders"
    }

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private var context: Context? = null
    private var channel: MethodChannel? = null
    private var binding: ActivityPluginBinding? = null

    override fun onAttachedToEngine(engine: FlutterPlugin.FlutterPluginBinding) {
        val context = engine.applicationContext.also { this.context = it }
        val channel = MethodChannel(engine.binaryMessenger, CHANNEL).also { this.channel = it }
        Reminders.attach(channel)
        channel.setMethodCallHandler { call, result ->
            when (call.method) {
                "reminders" -> background(result) {
                    Reminders.sync(context, call.argument<List<Map<String, Any?>>>("items") ?: emptyList())
                    null
                }
                "reminderEvents" -> background(result) { Reminders.takeEvents(context) }
                else -> result.notImplemented()
            }
        }
    }

    /** The engine is going: Reminders' events are kept for `reminderEvents` from now on. */
    override fun onDetachedFromEngine(engine: FlutterPlugin.FlutterPluginBinding) {
        channel?.let {
            it.setMethodCallHandler(null)
            Reminders.detach(it)
        }
        channel = null
        context = null
    }

    /** Runs [work] off the main thread (the store and AlarmManager), answering on it. */
    private fun background(result: MethodChannel.Result, work: () -> Any?) {
        io.execute {
            try {
                val answer = work()
                main.post { result.success(answer) }
            } catch (e: Exception) {
                main.post { result.error("reminders", e.message ?: e.toString(), null) }
            }
        }
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) {
        attach(binding)
        // Started by a reminder's notification: kept for Dart's
        // `reminderEvents` once it is up.
        Reminders.opened(binding.activity, binding.activity.intent, toDart = false)
    }

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) = attach(binding)

    override fun onDetachedFromActivityForConfigChanges() = detach()

    override fun onDetachedFromActivity() = detach()

    private fun attach(binding: ActivityPluginBinding) {
        this.binding = binding
        binding.addOnNewIntentListener(this)
    }

    private fun detach() {
        binding?.removeOnNewIntentListener(this)
        binding = null
    }

    /** The app was running: Dart is told at once (`reminderEvent`). */
    override fun onNewIntent(intent: Intent): Boolean {
        val activity = binding?.activity ?: return false
        Reminders.opened(activity, intent, toDart = true)
        return false
    }
}

/**
 * The app's own launch screen, for a reminder's notification to open (All
 * In One's was MainActivity; this works in any app).
 */
internal fun hostLaunchIntent(context: Context): Intent =
    context.packageManager.getLaunchIntentForPackage(context.packageName)
        ?.apply { setPackage(null) }
        ?: Intent(Intent.ACTION_MAIN).setPackage(context.packageName)
