package org.unifiedhub.truly_telephony

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel

/**
 * The phone's text messages for services/telephony.dart (SmsStore.kt does
 * the work).
 *
 *   `trustedmutuals/sms` (methods):
 *     threads -> conversations, newest first; null when not allowed
 *     messages(threadId) -> texts, oldest first; null when not allowed
 *     recent(before, beforeId, threadId, limit) -> texts of every conversation,
 *       newest first (the Command Center's READ_SMS); null when not allowed
 *     threadFor(addresses) -> the conversation's id, made if new
 *     send(address, body) -> "ok" | "denied" | "failed"
 *     sendMms(addresses, body, attachments [{path, mime}]) -> "ok" | "denied" | why not
 *     partFile(partId, contentType) -> a picture or file of an MMS, as a path
 *     markRead(threadId), deleteThread(threadId), deleteMessage(id) -> bool
 *     setSettings(deliveryReports) -> true (the SMS settings the phone acts on)
 *     birthdays -> contacts whose birthday is today [{contactId, name, number}]
 *     block(address) -> bool (Android's blocked numbers)
 *     smartReplies(messages [{text, mine, at, sender}]) -> up to three replies
 *   `trustedmutuals/sms/events` (events): {kind: received|changed, ...}
 */
class SmsChannel(private val activity: Activity, private val phone: PhoneChannel) {
    companion object {
        /**
         * Dart's listener, kept for the process: All In One's windows make
         * this channel again with each window (PlaceWindows.kt), and Dart
         * listens only once.
         */
        private var sink: EventChannel.EventSink? = null

        const val CHANNEL = "trustedmutuals/sms"
        const val EVENTS = "trustedmutuals/sms/events"
        val READ = arrayOf(Manifest.permission.READ_SMS, Manifest.permission.READ_CONTACTS)
        val SEND = arrayOf(Manifest.permission.SEND_SMS)

        /**
         * What touches texts: read, sent, changed or asked permission for.
         * Google Play's SMS policy lets a default SMS handler use SMS
         * permissions only while it is the default (2026-10-29: Spam Blocker
         * listed the texts behind "Set as default SMS app"), so none of
         * these answer, nor ask for a permission, until it is.
         */
        private val DEFAULT_ONLY = setOf(
            "threads", "messages", "search", "searchTerms", "recent", "threadFor",
            "sendMms", "partFile", "send", "markRead", "markMessageRead",
            "receivedSince", "deleteThread", "deleteMessage", "birthdays", "totals", "smartReplies",
            "sendDue", "releaseHeld", "commandPermissions", "askCommandPermissions",
        )
    }

    private val onEvent: (Map<String, Any?>) -> Unit = { sink?.success(it) }

    fun register(messenger: BinaryMessenger) {
        MethodChannel(messenger, CHANNEL).setMethodCallHandler(::handle)
        EventChannel(messenger, EVENTS).setStreamHandler(object : EventChannel.StreamHandler {
            override fun onListen(arguments: Any?, events: EventChannel.EventSink) {
                sink = events
                SmsStore.listen(onEvent)
            }

            override fun onCancel(arguments: Any?) {
                SmsStore.unlisten(onEvent)
                sink = null
            }
        })
    }

    private fun granted(permission: String) =
        ContextCompat.checkSelfPermission(activity, permission) == PackageManager.PERMISSION_GRANTED

    private fun handle(call: MethodCall, result: MethodChannel.Result) {
        val threadId = call.argument<Number>("threadId")?.toLong() ?: 0L
        if (call.method in DEFAULT_ONLY && !SmsStore.isDefault(activity)) {
            result.success(null)
            return
        }
        when (call.method) {
            // A page of them (the Hub loads its newest 20 first, the user
            // asked 2026-10-21); every one when no limit is given.
            "threads" -> reading(result, ask = call.argument<Boolean>("ask") != false) {
                SmsStore.threads(
                    activity,
                    limit = call.argument<Number>("limit")?.toInt() ?: 500,
                    offset = call.argument<Number>("offset")?.toInt() ?: 0,
                )
            }
            // A page of them, newest first; "before" (ms): the next page up.
            "messages" -> reading(result) {
                SmsStore.messages(
                    activity,
                    threadId,
                    call.argument<Number>("limit")?.toInt() ?: 500,
                    call.argument<Number>("before")?.toLong(),
                )
            }
            "search" -> reading(result) { SmsStore.search(activity, call.argument<String>("text") ?: "") }
            // "Contains AND" (the user asked, 2026-10-14): each term's threads.
            "searchTerms" -> reading(result) {
                call.argument<List<String>>("terms").orEmpty().distinct().associateWith { SmsStore.search(activity, it) }
            }
            "recent" -> reading(result) {
                SmsStore.recent(
                    activity,
                    call.argument<Number>("before")?.toLong(),
                    call.argument<Number>("beforeId")?.toLong(),
                    call.argument<Number>("threadId")?.toLong(),
                    call.argument<Number>("limit")?.toInt() ?: 100,
                )
            }
            "threadFor" -> background(result) {
                SmsStore.threadFor(activity, call.argument<List<String>>("addresses") ?: emptyList())
            }
            "sendMms" -> phone.withPermissions(SEND) {
                if (!granted(Manifest.permission.SEND_SMS)) {
                    result.success("denied")
                    return@withPermissions
                }
                val attachments = call.argument<List<Map<String, String>>>("attachments").orEmpty()
                    .map { MmsStore.Attachment(it["path"] ?: "", it["mime"] ?: "application/octet-stream") }
                Thread {
                    val said = try {
                        MmsStore.send(
                            activity,
                            call.argument<List<String>>("addresses") ?: emptyList(),
                            call.argument<String>("body") ?: "",
                            attachments,
                        )
                        "ok"
                    } catch (e: IllegalArgumentException) {
                        e.message ?: "failed"
                    } catch (e: Exception) {
                        "failed"
                    }
                    activity.runOnUiThread { result.success(said) }
                }.start()
            }
            "partFile" -> background(result) {
                MmsStore.partFile(
                    activity,
                    call.argument<Number>("partId")?.toLong() ?: 0L,
                    call.argument<String>("contentType"),
                )
            }
            "send" -> phone.withPermissions(SEND) {
                if (!granted(Manifest.permission.SEND_SMS)) {
                    result.success("denied")
                    return@withPermissions
                }
                try {
                    SmsStore.send(activity, call.argument<String>("address") ?: "", call.argument<String>("body") ?: "")
                    result.success("ok")
                } catch (e: Exception) {
                    result.success("failed")
                }
            }
            "markRead" -> background(result) {
                SmsStore.markRead(activity, threadId)
                true
            }
            "markMessageRead" -> background(result) {
                SmsStore.markMessageRead(activity, call.argument<Number>("id")?.toLong() ?: 0L)
                true
            }
            // A badge never asks for permission: none, no count.
            "receivedSince" -> if (!granted(Manifest.permission.READ_SMS)) {
                result.success(null)
            } else {
                background(result) {
                    SmsStore.receivedSince(activity, call.argument<Number>("since")?.toLong() ?: 0L)
                }
            }
            "deleteThread" -> background(result) { SmsStore.deleteThread(activity, threadId) }
            "deleteMessage" -> background(result) {
                SmsStore.deleteMessage(activity, call.argument<Number>("id")?.toLong() ?: 0L)
            }
            "setSettings" -> {
                SmsStore.setSettings(activity, call.argument<Boolean>("deliveryReports") == true)
                result.success(true)
            }
            // What texts and calls honour (QuietRules.kt); any left out stays.
            "setRules" -> background(result) {
                @Suppress("UNCHECKED_CAST")
                QuietRules.set(
                    activity,
                    doNotDisturb = call.argument<Boolean>("doNotDisturb"),
                    noMessages = call.argument<Boolean>("noMessages"),
                    noMessagesUntil = call.argument<Number>("noMessagesUntil")?.toLong(),
                    noCalls = call.argument<Boolean>("noCalls"),
                    noCallsUntil = call.argument<Number>("noCallsUntil")?.toLong(),
                    limits = call.argument<Map<String, Map<String, Any?>>>("limits"),
                    sounds = call.argument<Map<String, Map<String, Any?>>>("sounds"),
                )
                // No Messages may just have ended: what it held comes in.
                HeldSms.release(activity)
                true
            }
            // Not Receiving SMS Messages (Global) (QuietRules.kt, 2026-10-15).
            "noSms" -> background(result) { QuietRules.noSms(activity) }
            "setNoSms" -> background(result) {
                QuietRules.setNoSms(
                    activity,
                    on = call.argument<Boolean>("on") == true,
                    until = call.argument<Number>("until")?.toLong() ?: 0,
                    reply = call.argument<Boolean>("reply"),
                    text = call.argument<String>("text"),
                )
                // Turned off: what it held comes in.
                HeldSms.release(activity)
                QuietRules.noSms(activity)
            }
            // Bans on one contact (ContactBans.kt, 2026-10-16).
            "setBans" -> background(result) {
                @Suppress("UNCHECKED_CAST")
                ContactBans.set(
                    activity,
                    call.argument<Map<String, Map<String, Any?>>>("bans") ?: emptyMap(),
                    call.argument<String>("me"),
                )
                HeldSms.release(activity)
                true
            }
            "bans" -> background(result) { ContactBans.state(activity) }
            "heldCount" -> background(result) { HeldSms.count(activity) }
            "releaseHeld" -> background(result) { HeldSms.release(activity, all = call.argument<Boolean>("all") == true) }
            "schedule" -> background(result) {
                ScheduledSms.add(
                    activity,
                    call.argument<String>("address") ?: "",
                    call.argument<String>("body") ?: "",
                    call.argument<Number>("at")?.toLong() ?: System.currentTimeMillis(),
                )
            }
            "scheduled" -> background(result) {
                ScheduledSms.forAddress(activity, call.argument<String>("address") ?: "")
            }
            "cancelScheduled" -> background(result) {
                ScheduledSms.cancel(activity, call.argument<String>("id") ?: "")
            }
            "sendDue" -> background(result) {
                ScheduledSms.sendDue(activity)
                true
            }
            "birthdays" -> reading(result) { SmsStore.birthdaysToday(activity) }
            "block" -> background(result) { SmsStore.block(activity, call.argument<String>("address") ?: "") }
            "blockedNumbers" -> background(result) { SmsStore.blockedNumbers(activity) }
            "totals" -> reading(result) {
                SmsStore.totals(activity, (call.argument<Number>("since") ?: 0).toLong())
            }
            "smartReplies" -> smartReplies(call, result)
            // The texts our apps asked this one to send by itself
            // (AutoReplies.kt), for the conversation to mark them.
            "autoSent" -> background(result) { AutoReplies.sent(activity) }
            // What the Command Center may do here (Truly Suite Command
            // Center Client, 2026-10-11): {read, send, contacts}, and asking
            // for them all at once.
            "commandPermissions" -> result.success(commandPermissions())
            "askCommandPermissions" -> phone.withPermissions(READ + SEND) {
                result.success(commandPermissions())
            }
            else -> result.notImplemented()
        }
    }

    /**
     * Up to three short replies to the newest message of a conversation,
     * worked out on this phone ([SmartReplies]: ML Kit Smart Reply,
     * English only): empty when it has none, or the newest message is the
     * user's own.
     */
    private fun smartReplies(call: MethodCall, result: MethodChannel.Result) {
        val lines = call.argument<List<Map<String, Any?>>>("messages").orEmpty()
        val conversation = lines.mapNotNull { m ->
            val text = (m["text"] as? String)?.trim().orEmpty()
            if (text.isEmpty()) return@mapNotNull null
            SmartReplies.Line(
                text = text,
                at = (m["at"] as? Number)?.toLong() ?: System.currentTimeMillis(),
                mine = m["mine"] == true,
                sender = (m["sender"] as? String)?.ifEmpty { null } ?: "them",
            )
        }
        if (conversation.isEmpty()) {
            result.success(emptyList<String>())
            return
        }
        SmartReplies.suggest(conversation) { result.success(it) }
    }

    private fun commandPermissions(): Map<String, Boolean> = mapOf(
        "read" to granted(Manifest.permission.READ_SMS),
        "send" to granted(Manifest.permission.SEND_SMS),
        "contacts" to granted(Manifest.permission.READ_CONTACTS),
    )

    /**
     * Asks for READ_SMS if needed, then answers [block] off the main thread
     * (null when refused). [ask] false, for a read nobody asked for (the
     * Phone keypad's recent texts): never puts up the question, only reads
     * where already allowed.
     */
    private fun reading(result: MethodChannel.Result, ask: Boolean = true, block: () -> Any?) {
        if (!ask) {
            if (granted(Manifest.permission.READ_SMS)) background(result, block) else result.success(null)
            return
        }
        phone.withPermissions(READ) {
            if (!granted(Manifest.permission.READ_SMS)) {
                result.success(null)
                return@withPermissions
            }
            background(result, block)
        }
    }

    private fun background(result: MethodChannel.Result, block: () -> Any?) {
        Thread {
            val answer = try {
                block()
            } catch (e: Exception) {
                null
            }
            activity.runOnUiThread { result.success(answer) }
        }.start()
    }
}
