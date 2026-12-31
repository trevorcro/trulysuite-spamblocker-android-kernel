package com.trulysuite.truly_apps

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.telecom.TelecomManager
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.MethodChannel
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

/**
 * Our other apps (truly_apps, the user asked 2026-10-22):
 *
 *   trulysuite/apps  `installed` {id} -> whether that app is on the phone;
 *                    `fromPlay` {id} -> whether Google Play installed it
 *                    (2026-12-31);
 *                    `build` {id} -> its build number on this phone;
 *                    `open` {id} -> opened (its launcher activity), false
 *                    when it is not installed;
 *                    `store` {id} -> its page in the Play Store, else the
 *                    web page of it, false when neither opened;
 *                    `openSms` -> the phone's default texting app opened
 *                    (its main screen, else its new-message screen);
 *                    `launchable` -> every app with a home screen icon, {id,
 *                    name}; `icon` {id} -> its icon, a PNG;
 *                    `phoneAndMessaging` -> the ids of the phone's own two
 *                    (2026-12-31, A Truly Suite Launcher);
 *                    `settingsApp` -> the id of its Settings app, or null.
 *                    `mapsApp` -> the id of the maps app it came with, or null.
 *
 * Needs no permission: the ids it may see are in its manifest's <queries>.
 * `launchable` sees other apps only where the app itself names the launcher
 * intent there.
 */
class TrulyAppsPlugin : FlutterPlugin {
    private var channel: MethodChannel? = null

    /** Names and icons are read off the main thread: a hundred take a while. */
    private val reader = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private fun <T> read(result: MethodChannel.Result, work: () -> T) {
        reader.execute {
            val answer = try { Result.success(work()) } catch (e: Exception) { Result.failure(e) }
            main.post {
                answer.fold(
                    { result.success(it) },
                    { result.error("read", it.message, null) },
                )
            }
        }
    }

    override fun onAttachedToEngine(engine: FlutterPlugin.FlutterPluginBinding) {
        val app = engine.applicationContext
        channel = MethodChannel(engine.binaryMessenger, CHANNEL).apply {
            setMethodCallHandler { call, result ->
                val id = call.argument<String>("id") ?: ""
                when (call.method) {
                    "installed" -> result.success(launchIntent(app, id) != null)
                    "fromPlay" -> read(result) { installerOf(app, id) == PLAY }
                    "build" -> read(result) { buildOf(app, id) }
                    "open" -> result.success(open(app, id))
                    "store" -> result.success(store(app, id))
                    "openSms" -> result.success(openSms(app))
                    "launchable" -> read(result) { launchable(app) }
                    "icon" -> read(result) { icon(app, id) }
                    "phoneAndMessaging" -> read(result) { phoneAndMessaging(app) }
                    "settingsApp" -> read(result) {
                        Intent(android.provider.Settings.ACTION_SETTINGS)
                            .resolveActivity(app.packageManager)?.packageName
                    }
                    "mapsApp" -> read(result) { mapsApp(app) }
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
        reader.shutdown()
    }

    /** What installed [id], or null: a cable, say. Throws when it is not here. */
    private fun installerOf(context: Context, id: String): String? =
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            context.packageManager.getInstallSourceInfo(id).installingPackageName
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getInstallerPackageName(id)
        }

    /** Throws when [id] is not here. */
    private fun buildOf(context: Context, id: String): Long {
        val info = context.packageManager.getPackageInfo(id, 0)
        return if (android.os.Build.VERSION.SDK_INT >= 28) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
    }

    private fun launchable(context: Context): List<Map<String, String>> {
        val pm = context.packageManager
        val icons = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(icons, 0)
            .distinctBy { it.activityInfo.packageName }
            .filter { it.activityInfo.packageName != context.packageName }
            .map {
                mapOf(
                    "id" to it.activityInfo.packageName,
                    "name" to it.loadLabel(pm).toString(),
                )
            }
    }

    private fun icon(context: Context, id: String): ByteArray {
        val picture = context.packageManager.getApplicationIcon(id)
        val bitmap = Bitmap.createBitmap(ICON, ICON, Bitmap.Config.ARGB_8888)
        picture.setBounds(0, 0, ICON, ICON)
        picture.draw(Canvas(bitmap))
        return ByteArrayOutputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            bitmap.recycle()
            it.toByteArray()
        }
    }

    /**
     * What this phone calls and texts with. Where that is one of ours, which
     * the launcher shows already, the one the phone came with.
     */
    private fun phoneAndMessaging(context: Context): List<String> {
        val telecom = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
        // One switched off in the phone's settings does not open.
        fun opens(id: String?) = id?.takeIf { launchIntent(context, it) != null }
        val calls = telecom?.defaultDialerPackage
        val phone = opens(notOurs(calls))
            ?: (if (android.os.Build.VERSION.SDK_INT >= 29) opens(notOurs(telecom?.systemDialerPackage)) else null)
            ?: opens(calls)
        val sms = android.provider.Telephony.Sms.getDefaultSmsPackage(context)
        val texts = opens(notOurs(sms)) ?: MESSAGES.firstOrNull { opens(it) != null } ?: opens(sms)
        return listOfNotNull(phone, texts).distinct()
    }

    /** One that came with the phone and is switched on, by "show a place". */
    private fun mapsApp(context: Context): String? =
        context.packageManager
            .queryIntentActivities(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=maps")), 0)
            .map { it.activityInfo }
            .filter { it.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM != 0 }
            .firstOrNull { launchIntent(context, it.packageName) != null }
            ?.packageName

    private fun notOurs(id: String?): String? = id?.takeUnless { it.startsWith("com.trulysuite.") }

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
            .setPackage(PLAY)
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

        /** Google Play's own app. */
        private const val PLAY = "com.android.vending"

        /** An icon's side in pixels: 48 dp on the sharpest screens. */
        private const val ICON = 192

        /** The messaging apps phones come with: Google's, Samsung's. */
        private val MESSAGES = listOf("com.google.android.apps.messaging", "com.samsung.android.messaging")
    }
}
