package com.trulysuite.truly_battery

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.BatteryManager
import android.os.PowerManager
import android.provider.Settings
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.MethodChannel

/**
 * The battery, as the Truly apps ask about it (moved from Truly One's
 * MainActivity, 2026-11-09, so Truly Locate asks the same way):
 *
 *   trulysuite/battery
 *     unrestricted() -> whether Android leaves the app alone in the
 *                       background (Battery, Unrestricted; the user asked,
 *                       2026-10-28)
 *     openSettings() -> the app's page in Android's settings, where
 *                       Battery is; false when none would open
 *     level()        -> the charge, 0 to 100 (-1 unknown)
 *     charging()     -> whether it is charging (or full)
 *
 * No REQUEST_IGNORE_BATTERY_OPTIMIZATIONS permission (Play policy): the
 * user chooses Battery, Unrestricted, themselves.
 */
class TrulyBatteryPlugin : FlutterPlugin {
    companion object {
        const val CHANNEL = "trulysuite/battery"

        /** The charge, 0 to 100, or -1 when Android does not say. */
        fun level(context: Context): Int {
            val status = status(context) ?: return -1
            val level = status.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = status.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            return if (level >= 0 && scale > 0) level * 100 / scale else -1
        }

        fun charging(context: Context): Boolean {
            val state = status(context)?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            return state == BatteryManager.BATTERY_STATUS_CHARGING ||
                state == BatteryManager.BATTERY_STATUS_FULL
        }

        /** Android's last battery news (a sticky broadcast: no receiver kept), or null. */
        private fun status(context: Context): Intent? =
            try {
                context.applicationContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            } catch (e: Exception) {
                null
            }
    }

    private var channel: MethodChannel? = null

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        val context = binding.applicationContext
        channel = MethodChannel(binding.binaryMessenger, CHANNEL).apply {
            setMethodCallHandler { call, result ->
                when (call.method) {
                    "unrestricted" -> {
                        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager?
                        result.success(power?.isIgnoringBatteryOptimizations(context.packageName) ?: true)
                    }
                    // Background use switched off altogether (Android's
                    // "Allow background usage" off, "Restricted"), as apart
                    // from Optimized (2026-11-11: the user could not tell
                    // which they had). False before Android 9, which has none.
                    "backgroundOff" -> {
                        val activity = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager?
                        result.success(
                            if (android.os.Build.VERSION.SDK_INT >= 28) activity?.isBackgroundRestricted ?: false else false,
                        )
                    }
                    "openSettings" -> result.success(openSettings(context))
                    "level" -> result.success(level(context))
                    "charging" -> result.success(charging(context))
                    else -> result.notImplemented()
                }
            }
        }
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel?.setMethodCallHandler(null)
        channel = null
    }

    /** The app's own page in Android's settings (Battery is on it), else the list of apps' battery use. */
    private fun openSettings(context: Context): Boolean {
        val pages = listOf(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
        )
        for (page in pages) {
            try {
                context.startActivity(page.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return true
            } catch (e: ActivityNotFoundException) {
                // The next one.
            }
        }
        return false
    }
}
