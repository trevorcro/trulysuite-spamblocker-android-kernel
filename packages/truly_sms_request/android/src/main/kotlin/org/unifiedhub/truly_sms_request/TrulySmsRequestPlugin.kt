package org.unifiedhub.truly_sms_request

import android.app.Activity
import android.app.role.RoleManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Telephony
import android.util.Log
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.MethodChannel

/**
 * Asking for a text to be sent, from any Truly app (the user asked,
 * 2026-10-22). This app never sends one itself (no SMS permission):
 *   - when the phone's default SMS app is one of ours (an app with
 *     truly_sms's receiver), it is asked to send it ([askOurs]); it shows
 *     the text in the conversation, in a notification and in a bar in every
 *     Truly app;
 *   - otherwise, or when ours could not, the default SMS app is opened with
 *     the number and the text filled in ([compose]), and the user taps Send.
 *
 * For an app's own Kotlin (Spam Blocker's, in the background) and, through
 * [TrulySmsRequestPlugin], for Dart.
 */
object TrulySmsRequest {
    const val ACTION = "com.trulysuite.action.SEND_AUTO_REPLY"
    const val PERMISSION = "com.trulysuite.permission.SEND_AUTO_REPLY"

    /** The answers of ours, sent ordered (truly_telephony AutoReplies). */
    const val RESULT_SENT = 1
    const val RESULT_NOT_DEFAULT = 2
    const val RESULT_BAD = 3

    private const val TAG = "TrulySmsRequest"

    /**
     * The phone's default SMS app, or null. No permission needed.
     *
     * This app itself is asked of the SMS role first (Android 10+): Spam
     * Blocker, the SMS app's role holder, read "none set" (the user asked,
     * 2026-10-23: any Truly app with SMS is an acceptable texting app), and
     * getDefaultSmsPackage can answer null where the role says otherwise.
     */
    fun defaultSms(context: Context): String? {
        if (holdsSmsRole(context)) return context.packageName
        return try {
            Telephony.Sms.getDefaultSmsPackage(context)
        } catch (e: Exception) {
            null
        }
    }

    /** This app holds the phone's SMS role (Android 10+; earlier, the default SMS app's name). */
    fun holdsSmsRole(context: Context): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            context.getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_SMS) == true
        } else {
            Telephony.Sms.getDefaultSmsPackage(context) == context.packageName
        }
    } catch (e: Exception) {
        false
    }

    /** The default SMS app when it is one of ours (it has the shared receiver), else null. */
    fun oursIfDefault(context: Context): String? {
        val app = defaultSms(context) ?: return null
        return try {
            val found = context.packageManager.queryBroadcastReceivers(Intent(ACTION).setPackage(app), 0)
            if (found.isNotEmpty()) app else null
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Asks [app] (ours, the default SMS app) to send [body] to [number];
     * [done] is told its answer ([RESULT_SENT] when sent).
     */
    fun askOurs(
        context: Context,
        app: String,
        number: String,
        body: String,
        fromApp: String,
        reason: String?,
        done: (Int) -> Unit,
    ) {
        val intent = Intent(ACTION).setPackage(app)
            .putExtra("address", number)
            .putExtra("body", body)
            .putExtra("from_app", fromApp)
            .putExtra("reason", reason ?: "")
            // The foreground broadcast queue (the user saw a text take five
            // minutes, 2026-10-26): on the background one, an ordered
            // broadcast to another app's manifest receiver waits behind
            // every other app's.
            .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        try {
            context.sendOrderedBroadcast(
                intent,
                // The receiver needs no permission of its own: it requires
                // ours of the sender (truly_sms's manifest).
                null,
                object : BroadcastReceiver() {
                    override fun onReceive(c: Context, i: Intent) = done(resultCode)
                },
                null,
                RESULT_BAD,
                null,
                null,
            )
        } catch (e: Exception) {
            Log.w(TAG, "ask $app: $e")
            done(RESULT_BAD)
        }
    }

    /** The intent that opens the default SMS app with [number] and [body] filled in. */
    fun composeIntent(context: Context, number: String, body: String?): Intent {
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(number)))
        if (!body.isNullOrEmpty()) intent.putExtra("sms_body", body)
        defaultSms(context)?.let { app ->
            val aimed = Intent(intent).setPackage(app)
            if (aimed.resolveActivity(context.packageManager) != null) return aimed
        }
        return intent
    }

    /** Opens the default SMS app, [number] and [body] filled in, for the user to tap Send. */
    fun compose(context: Context, number: String, body: String?): Boolean = try {
        val intent = composeIntent(context, number, body)
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
    } catch (e: ActivityNotFoundException) {
        false
    } catch (e: Exception) {
        Log.w(TAG, "compose: $e")
        false
    }
}

/**
 * Channel `trulysuite/sms_request`:
 *   `send` {number, body, fromApp, reason} -> "sent" (our default SMS app
 *   sent it), "composer" (the default SMS app opened, filled in) or
 *   "failed";
 *   `compose` {number, body?} -> whether the default SMS app opened;
 *   `defaultSms` -> its package, `oursIsDefault` -> whether it is ours.
 */
class TrulySmsRequestPlugin : FlutterPlugin, ActivityAware {
    private var channel: MethodChannel? = null
    private var context: Context? = null
    private var activity: Activity? = null

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        context = binding.applicationContext
        channel = MethodChannel(binding.binaryMessenger, "trulysuite/sms_request").also {
            it.setMethodCallHandler { call, result ->
                val ctx: Context = activity ?: context ?: return@setMethodCallHandler result.success(null)
                val number = call.argument<String>("number").orEmpty().trim()
                val body = call.argument<String>("body")
                when (call.method) {
                    "send" -> {
                        if (number.count { c -> c.isDigit() } < 3 || body.isNullOrBlank()) {
                            result.success("failed")
                            return@setMethodCallHandler
                        }
                        val ours = TrulySmsRequest.oursIfDefault(ctx)
                        if (ours == null) {
                            result.success(if (TrulySmsRequest.compose(ctx, number, body)) "composer" else "failed")
                            return@setMethodCallHandler
                        }
                        TrulySmsRequest.askOurs(
                            ctx,
                            ours,
                            number,
                            body,
                            call.argument<String>("fromApp").orEmpty(),
                            call.argument<String>("reason"),
                        ) { code ->
                            if (code == TrulySmsRequest.RESULT_SENT) {
                                result.success("sent")
                            } else {
                                // Ours could not (no longer the default, say): the user sends it.
                                result.success(if (TrulySmsRequest.compose(ctx, number, body)) "composer" else "failed")
                            }
                        }
                    }
                    "compose" -> result.success(TrulySmsRequest.compose(ctx, number, body))
                    "defaultSms" -> result.success(TrulySmsRequest.defaultSms(ctx))
                    "oursIsDefault" -> result.success(TrulySmsRequest.oursIfDefault(ctx) != null)
                    else -> result.notImplemented()
                }
            }
        }
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel?.setMethodCallHandler(null)
        channel = null
        context = null
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) {
        activity = binding.activity
    }

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) {
        activity = binding.activity
    }

    override fun onDetachedFromActivityForConfigChanges() {
        activity = null
    }

    override fun onDetachedFromActivity() {
        activity = null
    }
}
