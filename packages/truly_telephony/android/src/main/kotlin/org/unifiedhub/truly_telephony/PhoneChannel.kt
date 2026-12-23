package org.unifiedhub.truly_telephony

import android.Manifest
import android.app.Activity
import android.app.role.RoleManager
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.provider.ContactsContract
import android.provider.Telephony
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel

/**
 * Switches truly_sms's "text with" door (SmsLinkActivity) back on before the
 * SMS role is asked for: an app that gives way to another of our texting
 * apps has it off while that one is the texting app (truly_sms's
 * SmsLinkSwitch.kt, the user asked 2026-10-26), and Android offers the role
 * only to an app with that door. Named, not linked: an app without truly_sms
 * has no such activity, and nothing happens.
 */
internal fun showSmsDoor(context: Context) {
    try {
        val door = android.content.ComponentName(context.packageName, "org.unifiedhub.truly_sms.SmsLinkActivity")
        val pm = context.packageManager
        if (pm.getComponentEnabledSetting(door) == PackageManager.COMPONENT_ENABLED_STATE_DISABLED) {
            pm.setComponentEnabledSetting(door, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, PackageManager.DONT_KILL_APP)
        }
    } catch (e: Exception) {
        // No truly_sms in this app.
    }
}

/**
 * The phone and SMS roles, the app's opening action and the permission
 * questions, for services/telephony.dart.
 *
 *   `trustedmutuals/phone` (methods):
 *     isDefault / requestDefault          -> the dialer role
 *     isDefaultSms / requestDefaultSms    -> the SMS role
 *     openDefaultApps(role)               -> Android's Default apps
 *     hasDialer -> whether truly_dialer is in this app (see [dialer])
 *     launchAction -> what the app was opened for (see [actionOf]), once
 *     voicemailAppInstalled / sendVoicemailLink(number) -> CallEvents.kt
 *     openCallSettings / openVoicemailSettings / batteryLevel
 *     setContactRingtone(number, uri)
 *
 * Being the phone app is truly_dialer's (the user asked, 2026-10-26: each
 * Play-restricted permission group in exactly one package, an app getting
 * it only by depending on that package): placing calls, the call log, the
 * calls themselves, the call over other apps, and the
 * `trustedmutuals/phone/calls` events. The channel's name stays this one,
 * so Dart is unchanged: every method not answered here goes to [dialer],
 * which truly_dialer's plugin sets (DialerMethods.kt). An app without
 * truly_dialer answers them "not implemented" (a MissingPluginException in
 * Dart) and its manifest has no CALL_PHONE, READ_CALL_LOG or
 * USE_FULL_SCREEN_INTENT.
 *
 * Dart is also told, through `action` on the method channel, when the app
 * is opened again for a number to dial, a text to write or a call.
 */
class PhoneChannel(val activity: Activity) {
    /**
     * Methods on this channel answered by another package (truly_dialer's
     * DialerMethods): true when [call] was its, answered on [result].
     */
    fun interface Methods {
        fun handle(phone: PhoneChannel, call: MethodCall, result: MethodChannel.Result): Boolean
    }

    companion object {
        const val CHANNEL = "trustedmutuals/phone"
        const val ROLE_CODE = 7310
        const val SMS_ROLE_CODE = 7311
        const val PERMISSION_CODE = 7312

        /**
         * The phone app's methods (placing calls, the call log, the calls),
         * set by truly_dialer's plugin as it attaches; null in an app
         * without truly_dialer. Kept for the process, as the plugin is.
         */
        @Volatile
        var dialer: Methods? = null

        /** What [intent] opened the app for, or null when it was not a phone or SMS thing. */
        fun actionOf(intent: Intent?): Map<String, Any?>? {
            if (intent == null) return null
            if (intent.getBooleanExtra(TrulyTelephonyPlugin.EXTRA_IN_CALL, false)) return mapOf("kind" to "inCall")
            // Opened again from Recents: the old intent comes back, its
            // conversation or link done with already (2026-10-27).
            if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return null
            // (All In One also opens a Truly chat from a push here; that is
            // the app's, not the phone's, and stays in All In One.)
            intent.getStringExtra(SmsStore.EXTRA_THREAD_ADDRESS)?.let {
                return mapOf(
                    "kind" to "sms",
                    "number" to it,
                    "threadId" to intent.getLongExtra(SmsStore.EXTRA_THREAD_ID, 0L),
                    // Words to write in: the Hub's Go To Conversation
                    // (the user asked, 2026-10-27).
                    "body" to intent.getStringExtra("sms_body"),
                )
            }
            val data = intent.data
            val scheme = data?.scheme?.lowercase()
            return when {
                intent.action == Intent.ACTION_DIAL && data == null -> mapOf("kind" to "dial", "number" to "")
                data != null && scheme == "tel" &&
                    (intent.action == Intent.ACTION_DIAL || intent.action == Intent.ACTION_VIEW) ->
                    mapOf(
                        "kind" to "dial",
                        "number" to data.schemeSpecificPart,
                        // The link as it came: Dart decodes it once
                        // (lib/services/compose_intent.dart).
                        "uri" to data.toString(),
                    )
                data != null &&
                    (intent.action == Intent.ACTION_SENDTO || intent.action == Intent.ACTION_VIEW) &&
                    scheme in setOf("sms", "smsto", "mms", "mmsto") -> mapOf(
                    "kind" to "sms",
                    // sms:+15550100,+15550101?body=hi
                    "number" to data.schemeSpecificPart.substringBefore('?'),
                    // The link as it came, still encoded: Dart reads the
                    // numbers and body= out of it once (ComposeIntent).
                    // Decoding here first and again there mangled "+",
                    // "%" and "&" in the words.
                    "uri" to data.toString(),
                    // Words handed as an extra are plain already.
                    "body" to (intent.getStringExtra("sms_body")
                        ?: intent.getStringExtra(Intent.EXTRA_TEXT)),
                )
                else -> null
            }
        }
    }

    private var channel: MethodChannel? = null

    /** The app's opening action, until Dart has asked for it. */
    var launchAction: Map<String, Any?>? = null

    private var pendingRole: MethodChannel.Result? = null
    private var pendingRoleCode = 0
    private var pendingPermission: ((Boolean) -> Unit)? = null

    fun register(messenger: BinaryMessenger) {
        channel = MethodChannel(messenger, CHANNEL).also { it.setMethodCallHandler(::handle) }
    }

    /** The app, already running, was opened for something new. */
    fun opened(intent: Intent) {
        val action = actionOf(intent) ?: return
        channel?.invokeMethod("action", action)
    }

    private fun handle(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "isDefault" -> result.success(isDefaultDialer())
            "requestDefault" -> requestRole(RoleManager.ROLE_DIALER, ROLE_CODE, result)
            "isDefaultSms" -> result.success(SmsStore.isDefault(activity))
            "requestDefaultSms" -> {
                showSmsDoor(activity)
                requestRole(RoleManager.ROLE_SMS, SMS_ROLE_CODE, result)
            }
            "openDefaultApps" -> openDefaultApps(call.argument<String>("role"), result)
            // Whether this app is a phone app at all (truly_dialer in it):
            // Dart's Telephony.hasDialer, so an app without it never asks
            // for a call or the log (2026-10-26).
            "hasDialer" -> result.success(dialer != null)
            "voicemailAppInstalled" -> result.success(CallEvents.voicemailAppInstalled(activity))
            "sendVoicemailLink" -> {
                CallEvents.sendVoicemailLink(activity, call.argument<String>("number") ?: "")
                result.success(null)
            }
            "openCallSettings" -> openCallSettings(result)
            "batteryLevel" -> result.success(batteryLevel())
            "openVoicemailSettings" -> openVoicemailSettings(result)
            "launchAction" -> {
                result.success(launchAction)
                launchAction = null
            }
            "setContactRingtone" -> setContactRingtone(
                call.argument<String>("number") ?: "",
                call.argument<String>("uri"),
                result,
            )
            // The phone app's (truly_dialer's DialerMethods), when it is in
            // this app; otherwise not implemented.
            else -> if (dialer?.handle(this, call, result) != true) result.notImplemented()
        }
    }

    /**
     * The ringtone of every contact in the address book with [number]: the
     * sound at [uri], or with none the phone's default (the contact card's
     * Phone call ringtone, the user asked, 2026-10-15). Telecom rings a
     * caller's contact ringtone itself, whichever app is the phone app, so
     * this is all a chosen one needs. Asks to change contacts first;
     * answers whether a contact was changed.
     */
    private fun setContactRingtone(number: String, uri: String?, result: MethodChannel.Result) {
        if (number.isBlank()) {
            result.success(false)
            return
        }
        withPermissions(arrayOf(Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS)) {
            Thread {
                val changed = try {
                    val resolver = activity.contentResolver
                    val ids = HashSet<Long>()
                    resolver.query(
                        Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number)),
                        arrayOf(ContactsContract.PhoneLookup._ID),
                        null,
                        null,
                        null,
                    )?.use { while (it.moveToNext()) ids.add(it.getLong(0)) }
                    var count = 0
                    for (id in ids) {
                        val values = ContentValues().apply {
                            if (uri.isNullOrEmpty()) {
                                putNull(ContactsContract.Contacts.CUSTOM_RINGTONE)
                            } else {
                                put(ContactsContract.Contacts.CUSTOM_RINGTONE, uri)
                            }
                        }
                        count += resolver.update(
                            ContentUris.withAppendedId(ContactsContract.Contacts.CONTENT_URI, id),
                            values,
                            null,
                            null,
                        )
                    }
                    count > 0
                } catch (e: Exception) {
                    false // Not allowed to change contacts, or no address book.
                }
                activity.runOnUiThread { result.success(changed) }
            }.start()
        }
    }

    // ------------------------------------------------------------- the roles

    /** Whether this app is the default phone app (DefaultRoles, the one check). */
    fun isDefaultDialer(): Boolean = org.unifiedhub.truly_device.DefaultRoles.isPhoneApp(activity)

    private fun roleHeld(code: Int) = if (code == ROLE_CODE) isDefaultDialer() else SmsStore.isDefault(activity)

    /** Android's Default apps settings, where a role the app holds can go to
     *  another app (the request prompt only takes a role, never gives one
     *  back, so a held role can only be changed here). The plain Settings
     *  screen where that page is missing. Answers whether a screen opened.
     *
     *  With [role] ("sms" or "dialer"), the picker for that one role first
     *  (RoleManager's MANAGE_DEFAULT_APP: one list, straight to the setting;
     *  the user asked, 2026-10-06). It is meant for the system, so a phone
     *  that refuses it (a SecurityException) gets the Default apps list. */
    private fun openDefaultApps(role: String?, result: MethodChannel.Result) {
        val roleName = when (role) {
            "sms" -> RoleManager.ROLE_SMS
            "dialer" -> RoleManager.ROLE_DIALER
            else -> null
        }
        val opened = listOfNotNull(
            if (roleName != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                Intent("android.intent.action.MANAGE_DEFAULT_APP")
                    .putExtra("android.intent.extra.ROLE_NAME", roleName)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            } else {
                null
            },
            Intent(android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            Intent(android.provider.Settings.ACTION_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ).any { intent ->
            try {
                activity.startActivity(intent)
                true
            } catch (e: Exception) {
                false
            }
        }
        result.success(opened)
    }

    /** Asks the user to make this the phone or SMS app; answers whether it is now. */
    private fun requestRole(role: String, code: Int, result: MethodChannel.Result) {
        if (roleHeld(code)) {
            result.success(true)
            return
        }
        if (pendingRole != null) {
            result.success(false)
            return
        }
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roles = activity.getSystemService(RoleManager::class.java)
            if (roles == null || !roles.isRoleAvailable(role)) {
                result.success(false)
                return
            }
            roles.createRequestRoleIntent(role)
        } else if (code == ROLE_CODE) {
            Intent(TelecomManager.ACTION_CHANGE_DEFAULT_DIALER)
                .putExtra(TelecomManager.EXTRA_CHANGE_DEFAULT_DIALER_PACKAGE_NAME, activity.packageName)
        } else {
            @Suppress("DEPRECATION")
            Intent(Telephony.Sms.Intents.ACTION_CHANGE_DEFAULT)
                .putExtra(Telephony.Sms.Intents.EXTRA_PACKAGE_NAME, activity.packageName)
        }
        pendingRole = result
        pendingRoleCode = code
        try {
            activity.startActivityForResult(intent, code)
        } catch (e: Exception) {
            pendingRole = null
            result.success(false)
        }
    }

    /** The plugin passes every activity result here first; true when it was ours. */
    fun onActivityResult(requestCode: Int): Boolean {
        if (requestCode != ROLE_CODE && requestCode != SMS_ROLE_CODE) return false
        val waiting = pendingRole
        pendingRole = null
        waiting?.success(roleHeld(pendingRoleCode))
        return true
    }

    // ------------------------------------------------------------ permissions

    /** Whether every one of [permissions] is allowed (truly_dialer's calls and log ask here too). */
    fun granted(permissions: Array<String>) = permissions.all {
        ContextCompat.checkSelfPermission(activity, it) == PackageManager.PERMISSION_GRANTED
    }

    /** The permissions this build's manifest has (a sub-app leaves some out). */
    private val declared: Set<String> by lazy {
        try {
            val info = if (Build.VERSION.SDK_INT >= 33) {
                activity.packageManager.getPackageInfo(
                    activity.packageName,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()),
                )
            } else {
                @Suppress("DEPRECATION")
                activity.packageManager.getPackageInfo(activity.packageName, PackageManager.GET_PERMISSIONS)
            }
            info.requestedPermissions?.toSet() ?: emptySet()
        } catch (e: Exception) {
            emptySet()
        }
    }

    /**
     * Runs [then] once [permissions] have been asked for (granted or not).
     * Those this build does not declare are never asked for: Android
     * refuses them at once, but still puts its permission screen up and
     * down, which pauses and resumes the app (2026-10-12: a read on every
     * resume looped).
     */
    fun withPermissions(permissions: Array<String>, then: () -> Unit) =
        askPermissions(permissions) { then() }

    /**
     * [withPermissions], telling [then] whether the question was settled:
     * false when it never reached the user, because one of ours was up
     * already or Android interrupted it (another app's request on screen,
     * such as the notifications one), so it is worth asking again later.
     */
    fun askPermissions(permissions: Array<String>, then: (Boolean) -> Unit) {
        val askable = permissions.filter {
            ContextCompat.checkSelfPermission(activity, it) != PackageManager.PERMISSION_GRANTED &&
                (declared.isEmpty() || it in declared)
        }
        if (askable.isEmpty()) {
            then(true)
            return
        }
        if (pendingPermission != null) {
            then(false)
            return
        }
        pendingPermission = then
        ActivityCompat.requestPermissions(activity, askable.toTypedArray(), PERMISSION_CODE)
    }

    fun onPermissionsResult(requestCode: Int, grantResults: IntArray): Boolean {
        if (requestCode != PERMISSION_CODE) return false
        val then = pendingPermission
        pendingPermission = null
        // No results: interrupted rather than answered (Android's own
        // documentation), as when another request was on screen.
        then?.invoke(grantResults.isNotEmpty())
        return true
    }

    // ------------------------------------------------------- phone settings

    /** This phone's battery charge, 0..100, or -1 when it cannot be read. */
    private fun batteryLevel(): Int = try {
        val manager = activity.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    } catch (e: Exception) {
        -1
    }

    /** Opens the phone's voicemail settings. Answers whether one opened. */
    private fun openVoicemailSettings(result: MethodChannel.Result) {
        val intents = listOf(
            Intent(TelephonyManager.ACTION_CONFIGURE_VOICEMAIL)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            Intent("android.settings.VOICEMAIL_SETTINGS")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            Intent(TelecomManager.ACTION_SHOW_CALL_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        for (intent in intents) {
            try {
                activity.startActivity(intent)
                result.success(true)
                return
            } catch (e: Exception) {
                // Try the next.
            }
        }
        result.success(false)
    }

    /**
     * Opens the phone's own call settings (the standard Android phone app's
     * settings the user asked for): the Telecom call-settings screen, else
     * the dialer's app info. Answers whether a screen opened.
     */
    private fun openCallSettings(result: MethodChannel.Result) {
        val intents = listOf(
            Intent(TelecomManager.ACTION_SHOW_CALL_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            Intent("android.settings.CALL_SETTINGS")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        for (intent in intents) {
            try {
                activity.startActivity(intent)
                result.success(true)
                return
            } catch (e: Exception) {
                // Try the next one.
            }
        }
        result.success(false)
    }
}
