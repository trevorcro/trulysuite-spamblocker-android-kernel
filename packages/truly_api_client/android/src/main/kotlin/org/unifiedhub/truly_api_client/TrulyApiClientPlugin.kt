package org.unifiedhub.truly_api_client

import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.MethodChannel

/**
 * What trulysuite.com knows this device by, as a plugin (truly_api_client,
 * the user asked 2026-10-21):
 *
 *   trustedmutuals/device  `deviceKey`: ANDROID_ID, one per app-signing
 *                          key and phone user, the same after a reinstall.
 *                          Needs no permission.
 *
 * The same channel and call as All In One's MainActivity, so the Dart code
 * (DeviceId) is unchanged. An app must not register both this plugin and
 * its own copy.
 */
class TrulyApiClientPlugin : FlutterPlugin {
    private var channel: MethodChannel? = null

    override fun onAttachedToEngine(engine: FlutterPlugin.FlutterPluginBinding) {
        val app = engine.applicationContext
        channel = MethodChannel(engine.binaryMessenger, CHANNEL).apply {
            setMethodCallHandler { call, result ->
                when (call.method) {
                    "deviceKey" -> result.success(deviceKey(app))
                    else -> result.notImplemented()
                }
            }
        }
    }

    override fun onDetachedFromEngine(engine: FlutterPlugin.FlutterPluginBinding) {
        channel?.setMethodCallHandler(null)
        channel = null
    }

    @SuppressLint("HardwareIds")
    private fun deviceKey(app: Context): String? =
        Settings.Secure.getString(app.contentResolver, Settings.Secure.ANDROID_ID)

    companion object {
        const val CHANNEL = "trustedmutuals/device"
    }
}
