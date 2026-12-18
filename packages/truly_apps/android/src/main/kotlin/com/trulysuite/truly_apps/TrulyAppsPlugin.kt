package com.trulysuite.truly_apps

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.MethodChannel

/**
 * Our other apps (truly_apps, the user asked 2026-10-22):
 *
 *   trulysuite/apps  `installed` {id} -> whether that app is on the phone;
 *                    `open` {id} -> opened (its launcher activity), false
 *                    when it is not installed;
 *                    `store` {id} -> its page in the Play Store, else the
 *                    web page of it, false when neither opened;
 *                    `openSms` -> the phone's default texting app opened
 *                    (its main screen, else its new-message screen).
 *
 * Needs no permission: the ids it may see are in its manifest's <queries>.
 */
class TrulyAppsPlugin : FlutterPlugin {
    private var channel: MethodChannel? = null

    override fun onAttachedToEngine(engine: FlutterPlugin.FlutterPluginBinding) {
        val app = engine.applicationContext
        channel = MethodChannel(engine.binaryMessenger, CHANNEL).apply {
            setMethodCallHandler { call, result ->
                val id = call.argument<String>("id") ?: ""
                when (call.method) {
                    "installed" -> result.success(launchIntent(app, id) != null)
                    "open" -> result.success(open(app, id))
                    "store" -> result.success(store(app, id))
                    "openSms" -> result.success(openSms(app))
                    // The default texting app's package, or null (2026-10-27).
                    "defaultSms" -> result.success(
                        try { android.provider.Telephony.Sms.getDefaultSmsPackage(app) } catch (e: Exception) { null },
                    )
                    // [id] opened on a conversation, the way its own text
                    // notification opens it: smsAddress, and sms_body when
                    // there are words (truly_sms SmsOpenings; 2026-10-27).
                    "openTexts" -> result.success(
                        launchIntent(app, id)?.let { launch ->
                            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            call.argument<String>("address")?.let { launch.putExtra("smsAddress", it) }
                            call.argument<String>("body")?.takeIf { it.isNotEmpty() }?.let { launch.putExtra("sms_body", it) }
                            start(app, launch)
                        } ?: false,
                    )
                    else -> result.notImplemented()
                }
            }
        }
    }

    override fun onDetachedFromEngine(engine: FlutterPlugin.FlutterPluginBinding) {
        channel?.setMethodCallHandler(null)
        channel = null
    }

    private fun launchIntent(context: Context, id: String): Intent? =
        if (id.isEmpty()) null else context.packageManager.getLaunchIntentForPackage(id)

    private fun open(context: Context, id: String): Boolean {
        val intent = launchIntent(context, id) ?: return false
        return start(context, intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** The Play Store's page for [id]; without the Play Store, its web page. */
    private fun store(context: Context, id: String): Boolean {
        if (id.isEmpty()) return false
        val play = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$id"))
            .setPackage("com.android.vending")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (start(context, play)) return true
        val web = Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$id"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return start(context, web)
    }

    /**
     * The default texting app's own screen (the Phone's SMS button, the user
     * asked 2026-10-24); without one that says it is the messaging app, its
     * new-message screen through smsto:.
     */
    private fun openSms(context: Context): Boolean {
        val main = Intent.makeMainSelectorActivity(
            Intent.ACTION_MAIN, Intent.CATEGORY_APP_MESSAGING,
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (start(context, main)) return true
        val compose = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return start(context, compose)
    }

    private fun start(context: Context, intent: Intent): Boolean = try {
        context.startActivity(intent)
        true
    } catch (e: ActivityNotFoundException) {
        false
    } catch (e: SecurityException) {
        false
    }

    companion object {
        const val CHANNEL = "trulysuite/apps"
    }
}
