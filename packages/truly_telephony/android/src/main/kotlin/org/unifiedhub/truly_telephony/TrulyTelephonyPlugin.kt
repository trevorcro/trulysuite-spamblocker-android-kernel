package org.unifiedhub.truly_telephony

import android.app.Activity
import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Telephony
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.PluginRegistry

/**
 * Calls and texts through the phone as a plugin (truly_telephony, the user
 * asked 2026-10-21: the standalone Phone and SMS apps, and later All In One,
 * on one copy). What All In One's MainActivity does for these channels is
 * done here, with the activity once one is attached:
 *
 *   trustedmutuals/phone             PhoneChannel.kt: the phone and SMS
 *                                    roles, the opening action, permissions
 *   trustedmutuals/sms (+ /events)   SmsChannel.kt, SmsStore.kt, MmsStore.kt:
 *                                    the SMS role, texts and picture messages
 *
 * Cellular calls, the call log, the in-call screen and the
 * trustedmutuals/phone/calls events are truly_dialer's (TrulyDialerPlugin,
 * the user asked, 2026-10-26: each Play-restricted permission group in
 * exactly one package), answering on PhoneChannel through
 * PhoneChannel.dialer: an app is a phone app only by depending on it.
 * Role requests and permission questions are answered back to PhoneChannel.
 * The same channels and calls as All In One's, so the Dart code is
 * unchanged. An app must not register both this plugin and its own copies.
 */
class TrulyTelephonyPlugin :
    FlutterPlugin,
    ActivityAware,
    PluginRegistry.ActivityResultListener,
    PluginRegistry.RequestPermissionsResultListener,
    PluginRegistry.NewIntentListener {

    companion object {
        /**
         * Opened by truly_dialer's PhoneInCallService: show the in-call
         * screen, over the lock screen too (TrulyDialerPlugin). Read here
         * for the opening action (PhoneChannel.actionOf).
         */
        const val EXTRA_IN_CALL = "inCall"

        /** "truly.requestRole" = "sms": another of our apps asks this one to ask for the SMS role. */
        const val EXTRA_REQUEST_ROLE = "truly.requestRole"
        private const val SMS_ROLE_ASK = 7303

        /** The app's own screen (its launch activity), whichever app uses this plugin. */
        fun launchIntent(context: Context): Intent =
            (context.packageManager.getLaunchIntentForPackage(context.packageName)
                ?: Intent().setPackage(context.packageName))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }

    private var messenger: BinaryMessenger? = null
    private var binding: ActivityPluginBinding? = null
    private var phone: PhoneChannel? = null

    override fun onAttachedToEngine(engine: FlutterPlugin.FlutterPluginBinding) {
        messenger = engine.binaryMessenger
    }

    override fun onDetachedFromEngine(engine: FlutterPlugin.FlutterPluginBinding) {
        messenger = null
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) = attach(binding)

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) = attach(binding)

    override fun onDetachedFromActivityForConfigChanges() = detach()

    override fun onDetachedFromActivity() = detach()

    private fun attach(binding: ActivityPluginBinding) {
        this.binding = binding
        binding.addActivityResultListener(this)
        binding.addRequestPermissionsResultListener(this)
        binding.addOnNewIntentListener(this)
        val messenger = messenger ?: return
        val activity = binding.activity
        val intent = activity.intent
        val phone = PhoneChannel(activity).also { this.phone = it }
        // What the app was opened for (a call, dial, a text), until Dart asks.
        phone.launchAction = PhoneChannel.actionOf(intent)
        phone.register(messenger)
        SmsChannel(activity, phone).register(messenger)
        askForSmsRole(activity, intent)
    }

    /**
     * Opened by another of our apps to become the default SMS app (the user
     * asked, 2026-10-21; shared 2026-10-22 by every app with truly_sms): an
     * app may only ask for its own role, so the other opens this one with
     * "truly.requestRole" = "sms", and this one shows Android's own
     * question. Only an app that can be the SMS app (truly_sms's receivers
     * in its manifest) asks.
     */
    private fun askForSmsRole(activity: Activity, intent: Intent?) {
        if (intent?.getStringExtra(EXTRA_REQUEST_ROLE) != "sms") return
        intent.removeExtra(EXTRA_REQUEST_ROLE)
        if (!canBeSmsApp(activity)) return
        showSmsDoor(activity)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roles = activity.getSystemService(RoleManager::class.java) ?: return
            if (roles.isRoleAvailable(RoleManager.ROLE_SMS) && !roles.isRoleHeld(RoleManager.ROLE_SMS)) {
                @Suppress("DEPRECATION")
                activity.startActivityForResult(roles.createRequestRoleIntent(RoleManager.ROLE_SMS), SMS_ROLE_ASK)
            }
        } else {
            @Suppress("DEPRECATION")
            activity.startActivity(
                Intent(Telephony.Sms.Intents.ACTION_CHANGE_DEFAULT)
                    .putExtra(Telephony.Sms.Intents.EXTRA_PACKAGE_NAME, activity.packageName),
            )
        }
    }

    /** Whether this app has the SMS role's parts (truly_sms's SMS_DELIVER receiver). */
    private fun canBeSmsApp(context: Context): Boolean = try {
        context.packageManager.queryBroadcastReceivers(
            Intent(Telephony.Sms.Intents.SMS_DELIVER_ACTION).setPackage(context.packageName),
            0,
        ).isNotEmpty()
    } catch (e: Exception) {
        false
    }

    private fun detach() {
        binding?.removeActivityResultListener(this)
        binding?.removeRequestPermissionsResultListener(this)
        binding?.removeOnNewIntentListener(this)
        binding = null
        phone = null
    }

    override fun onNewIntent(intent: Intent): Boolean {
        binding?.activity?.let { askForSmsRole(it, intent) }
        phone?.opened(intent)
        return false
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean =
        phone?.onActivityResult(requestCode) ?: false

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ): Boolean = phone?.onPermissionsResult(requestCode, grantResults) ?: false
}
