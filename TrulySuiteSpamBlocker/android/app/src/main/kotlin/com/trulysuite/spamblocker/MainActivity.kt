package com.trulysuite.spamblocker

import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.telecom.TelecomManager
import androidx.core.app.NotificationManagerCompat
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel

/**
 * Truly Suite Voicemail's phone side for Dart ("truly_suite_voicemail/native";
 * lib/services/voicemail_native.dart): auto-reply's settings and what it
 * kept (AutoReply.kt), missed calls from the call state (MissedCalls.kt), the
 * call-screening role (StraightToVoicemail.kt), and the default SMS and
 * phone apps, checked and recommended (the user asked, 2026-10-21).
 */
class MainActivity : FlutterActivity() {
    private var roleResult: MethodChannel.Result? = null

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, CHANNEL).setMethodCallHandler { call, result ->
            try {
                when (call.method) {
                    "configure" -> {
                        AutoReply.configure(this, call.arguments as? Map<*, *> ?: emptyMap<Any, Any>())
                        result.success(null)
                    }
                    "configureSpam" -> {
                        SpamFilter.configure(this, call.arguments as? Map<*, *> ?: emptyMap<Any, Any>())
                        result.success(null)
                    }
                    // Spam filtering's list and log (the user asked,
                    // 2026-10-21): where Dart writes the list, the
                    // country it is for, and what was blocked or silenced.
                    "configureCallerId" -> {
                        CallerId.configure(this, call.arguments as? Map<*, *> ?: emptyMap<Any, Any>())
                        result.success(null)
                    }
                    "country" -> result.success(SpamFilter.country(this))
                    "spamListPath" -> result.success(SpamFilter.listFile(this).absolutePath)
                    "spamListSize" -> result.success(SpamFilter.listSize(this))
                    "spamLog" -> result.success(SpamFilter.logged(this))
                    "clearSpamLog" -> {
                        SpamFilter.clearLog(this)
                        result.success(null)
                    }
                    "status" -> result.success(status())
                    "recentCalls" -> result.success(AutoReply.recentCalls(this))
                    "takePending" -> result.success(AutoReply.takePending(this))
                    "requestScreeningRole" -> requestScreeningRole(result)
                    "openDefaultApps" -> {
                        startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
                        result.success(null)
                    }
                    // Our other app opened, asked to request its own role
                    // (an app may ask only for itself).
                    "openForRole" -> {
                        val app = call.argument<String>("package") ?: ""
                        val role = call.argument<String>("role") ?: ""
                        val launch = packageManager.getLaunchIntentForPackage(app)
                        if (launch == null) {
                            result.success(false)
                        } else {
                            startActivity(launch.putExtra("truly.requestRole", role).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            result.success(true)
                        }
                    }
                    else -> result.notImplemented()
                }
            } catch (e: Exception) {
                result.error("voicemail", e.message, null)
            }
        }
    }

    private fun installed(app: String) = try {
        packageManager.getPackageInfo(app, 0)
        true
    } catch (e: Exception) {
        false
    }

    /** The name the launcher shows for [app], or null. */
    private fun labelOf(app: String?): String? = try {
        if (app == null) null
        else packageManager.getApplicationLabel(packageManager.getApplicationInfo(app, 0)).toString()
    } catch (e: Exception) {
        null
    }

    private fun status(): Map<String, Any?> {
        val telecom = getSystemService(TELECOM_SERVICE) as? TelecomManager
        val roles = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) getSystemService(RoleManager::class.java) else null
        val sms = AutoReply.defaultSms(this)
        val dialer = telecom?.defaultDialerPackage
        return mapOf(
            // The phone's call state readable (READ_PHONE_STATE): missed
            // calls seen (MissedCalls.kt, 2026-11-16).
            "phoneState" to MissedCalls.canReadState(this),
            "screeningAvailable" to (roles?.isRoleAvailable(RoleManager.ROLE_CALL_SCREENING) == true),
            "screening" to (roles?.isRoleHeld(RoleManager.ROLE_CALL_SCREENING) == true),
            "defaultSms" to sms,
            "defaultDialer" to dialer,
            // Their names, for Settings' Default apps card (the user asked,
            // 2026-10-21).
            "defaultSmsLabel" to labelOf(sms),
            "defaultDialerLabel" to labelOf(dialer),
            "smsInstalled" to installed(AutoReply.SMS_APP),
            // The default SMS app is one of ours (Truly Suite SMS, with
            // truly_sms's receiver): missed callers are texted by themselves.
            "smsIsTruly" to (org.unifiedhub.truly_sms_request.TrulySmsRequest.oursIfDefault(this) != null),
            "phoneInstalled" to installed(AutoReply.PHONE),
            "notifications" to NotificationManagerCompat.from(this).areNotificationsEnabled(),
        )
    }

    private fun requestScreeningRole(result: MethodChannel.Result) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            result.success(false)
            return
        }
        val roles = getSystemService(RoleManager::class.java)
        if (roles == null || !roles.isRoleAvailable(RoleManager.ROLE_CALL_SCREENING)) {
            result.success(false)
            return
        }
        if (roles.isRoleHeld(RoleManager.ROLE_CALL_SCREENING)) {
            result.success(true)
            return
        }
        roleResult = result
        @Suppress("DEPRECATION")
        startActivityForResult(roles.createRequestRoleIntent(RoleManager.ROLE_CALL_SCREENING), SCREENING_REQUEST)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == SCREENING_REQUEST) {
            val held = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_CALL_SCREENING) == true
            roleResult?.success(held)
            roleResult = null
        }
    }

    companion object {
        private const val CHANNEL = "truly_suite_voicemail/native"
        private const val SCREENING_REQUEST = 7303
    }
}
