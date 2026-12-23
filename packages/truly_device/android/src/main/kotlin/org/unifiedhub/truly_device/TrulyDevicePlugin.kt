package org.unifiedhub.truly_device

import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.BinaryMessenger

/**
 * The phone's own contacts as a plugin (truly_device, the user asked
 * 2026-10-21: the standalone Hub, Phone, SMS and Contacts apps, and later
 * All In One, on one copy):
 *
 *   trustedmutuals/contacts          ContactsChannel.kt: the contacts'
 *                                    accounts and the phone's editor (with
 *                                    an activity); reads only: copying,
 *                                    deleting and marking contacts are
 *                                    truly_contacts_write's (2026-11-01)
 *   trustedmutuals/shared_frequency  SharedFrequency.kt: Frequently
 *                                    Contacted, shared by our apps
 *
 * The same channels and calls as All In One's, so the Dart code is
 * unchanged. An app must not register both this plugin and its own copies.
 */
class TrulyDevicePlugin : FlutterPlugin, ActivityAware {
    private var messenger: BinaryMessenger? = null

    override fun onAttachedToEngine(engine: FlutterPlugin.FlutterPluginBinding) {
        messenger = engine.binaryMessenger
        // Needs no activity: the provider answers our other apps, and this
        // asks theirs.
        SharedFrequency.register(engine.applicationContext, engine.binaryMessenger)
    }

    override fun onDetachedFromEngine(engine: FlutterPlugin.FlutterPluginBinding) {
        messenger = null
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) = attach(binding)

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) = attach(binding)

    override fun onDetachedFromActivityForConfigChanges() {}

    override fun onDetachedFromActivity() {}

    private fun attach(binding: ActivityPluginBinding) {
        val messenger = messenger ?: return
        ContactsChannel(binding.activity).register(messenger)
    }
}
