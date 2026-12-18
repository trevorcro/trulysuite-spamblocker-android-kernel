package org.unifiedhub.truly_hub

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.PluginRegistry

/**
 * The Hub's Android side as a plugin of its own (the user asked,
 * 2026-10-21: packages/truly_hub, for Truly Suite Hub and, later, All In
 * One). What All In One's MainActivity does for these channels is done
 * here, made with the activity once one is attached:
 *
 *   trustedmutuals/hub (+ /events)   HubChannel.kt, HubStore.kt (other apps'
 *                                    chats through notification access)
 *   trustedmutuals/frequency         FrequencyChannel.kt (how much the
 *                                    phone talks with each contact)
 *   trustedmutuals/ringtone          RingtoneChannel (a person's sound)
 *
 * The same channel names and calls as All In One's, so the Dart code is
 * unchanged. An app must not register both this plugin and its own copies.
 * Texts and calls are truly_telephony's.
 */
class TrulyHubPlugin :
    FlutterPlugin,
    ActivityAware,
    PluginRegistry.ActivityResultListener,
    PluginRegistry.RequestPermissionsResultListener {

    private var messenger: BinaryMessenger? = null
    private var binding: ActivityPluginBinding? = null
    private var permissions: Permissions? = null
    private var ringtones: RingtoneChannel? = null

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
        val activity = binding.activity
        val messenger = messenger ?: return
        val asks = Permissions(activity).also { permissions = it }
        HubChannel(activity).register(messenger)
        FrequencyChannel(activity) { wanted, settled -> asks.ask(wanted, settled) }
            .register(messenger)
        ringtones = RingtoneChannel(activity).also { it.register(messenger) }
    }

    private fun detach() {
        binding?.removeActivityResultListener(this)
        binding?.removeRequestPermissionsResultListener(this)
        binding = null
        permissions = null
        ringtones = null
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean =
        ringtones?.onActivityResult(requestCode, resultCode, data) ?: false

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ): Boolean = this.permissions?.onResult(requestCode) ?: false
}

/**
 * Android's permission question for the channels, one at a time: [ask]'s
 * answer is whether the question was settled (asked and answered, or
 * nothing to ask), false when another question was already showing, so
 * Dart asks again later (as All In One's PhoneChannel.askPermissions).
 */
internal class Permissions(private val activity: Activity) {
    companion object {
        const val CODE = 7451
    }

    private var pending: ((Boolean) -> Unit)? = null

    fun ask(wanted: Array<String>, settled: (Boolean) -> Unit) {
        val askable = wanted.filter {
            ContextCompat.checkSelfPermission(activity, it) != PackageManager.PERMISSION_GRANTED
        }
        if (askable.isEmpty()) {
            settled(true)
            return
        }
        if (pending != null) {
            settled(false)
            return
        }
        pending = settled
        ActivityCompat.requestPermissions(activity, askable.toTypedArray(), CODE)
    }

    /** True when the answer was ours. */
    fun onResult(requestCode: Int): Boolean {
        if (requestCode != CODE) return false
        val waiting = pending
        pending = null
        waiting?.invoke(true)
        return true
    }
}

/**
 * A person's sound for their messages (or ringtone for their calls): the
 * phone's own list to pick from, and playing the one picked, on the
 * `trustedmutuals/ringtone` channel. All In One's MainActivity's, moved.
 *
 *   pick({current?, ringtone}) -> {uri, title} or null when backed out of
 *   play({uri?, ringtone})     -> plays it (the default for null)
 */
internal class RingtoneChannel(private val activity: Activity) {
    companion object {
        const val CHANNEL = "trustedmutuals/ringtone"
        const val CODE = 6519
    }

    /** The Dart call waiting on the ringtone list, if it is open. */
    private var pending: MethodChannel.Result? = null

    /** The sound playing now, stopped when another starts. */
    private var playing: Ringtone? = null

    fun register(messenger: BinaryMessenger) {
        MethodChannel(messenger, CHANNEL).setMethodCallHandler { call, result ->
            when (call.method) {
                "pick" -> pick(
                    call.argument<String>("current"),
                    call.argument<Boolean>("ringtone") == true,
                    result,
                )
                "play" -> {
                    play(call.argument<String>("uri"), call.argument<Boolean>("ringtone") == true)
                    result.success(null)
                }
                else -> result.notImplemented()
            }
        }
    }

    private fun pick(current: String?, ringtone: Boolean, result: MethodChannel.Result) {
        if (pending != null) {
            result.success(null)
            return
        }
        pending = result
        val type = if (ringtone) RingtoneManager.TYPE_RINGTONE else RingtoneManager.TYPE_NOTIFICATION
        val intent = Intent(RingtoneManager.ACTION_RINGTONE_PICKER).apply {
            putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, type)
            putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
            putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false)
            putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, current?.let { Uri.parse(it) })
        }
        try {
            activity.startActivityForResult(intent, CODE)
        } catch (e: Exception) {
            pending = null
            result.success(null)
        }
    }

    /**
     * Plays [uri], or the phone's default sound for null. A ringtone is a
     * call's, played to hear it when chosen: stopped after a few seconds.
     */
    private fun play(uri: String?, ringtone: Boolean) {
        try {
            playing?.stop()
            val type = if (ringtone) RingtoneManager.TYPE_RINGTONE else RingtoneManager.TYPE_NOTIFICATION
            val target = uri?.let { Uri.parse(it) } ?: RingtoneManager.getDefaultUri(type)
            val sound = RingtoneManager.getRingtone(activity.applicationContext, target)?.also { it.play() }
            playing = sound
            if (ringtone && sound != null) {
                Handler(Looper.getMainLooper()).postDelayed({
                    if (playing === sound) sound.stop()
                }, 5_000)
            }
        } catch (e: Exception) {
            // A sound is a nicety; the message has arrived regardless.
        }
    }

    /** True when the result was the picker's. */
    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != CODE) return false
        val waiting = pending
        pending = null
        val picked = if (resultCode == Activity.RESULT_OK && data != null) {
            @Suppress("DEPRECATION")
            data.getParcelableExtra<Uri>(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
        } else {
            null // Backed out of.
        }
        if (picked == null) {
            waiting?.success(null)
        } else {
            val title = try {
                RingtoneManager.getRingtone(activity, picked)?.getTitle(activity)
            } catch (e: Exception) {
                null
            }
            waiting?.success(mapOf("uri" to picked.toString(), "title" to title))
        }
        return true
    }
}
