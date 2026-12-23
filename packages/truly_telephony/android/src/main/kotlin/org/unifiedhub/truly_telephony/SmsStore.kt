package org.unifiedhub.truly_telephony

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.role.RoleManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.BlockedNumberContract
import android.provider.ContactsContract
import android.provider.Telephony
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import com.trulysuite.truly_unseen_notifications.SeenNotifications

/**
 * Text messages (SMS) in the phone's own message store, the one every SMS
 * app shares. Reading needs READ_SMS; writing, marking read and deleting
 * are only allowed to the default SMS app, which also has to file each
 * text it sends or receives itself — Android files them for the others.
 *
 * Picture and group messages (MMS) are not downloaded or shown: see
 * [MmsPushReceiver].
 */
object SmsStore {
    /** On a notification tap: open the conversation with this address. */
    const val EXTRA_THREAD_ADDRESS = "smsAddress"
    const val EXTRA_THREAD_ID = "smsThreadId"
    const val EXTRA_REPLY = "smsReply"
    private const val CHANNEL = "sms_incoming"

    private val listeners = mutableSetOf<(Map<String, Any?>) -> Unit>()

    fun listen(listener: (Map<String, Any?>) -> Unit) {
        listeners.add(listener)
    }

    fun unlisten(listener: (Map<String, Any?>) -> Unit) {
        listeners.remove(listener)
    }

    /** Tells the open app, from the main thread, that the store changed. */
    fun changed(context: Context, event: Map<String, Any?>) {
        android.os.Handler(context.mainLooper).post {
            for (listener in listeners.toList()) listener(event)
        }
    }

    /**
     * Whether this app is the default SMS app. On Android 10+ the SMS role
     * is what the prompt grants, so the role is asked about, as the phone
     * role is (PhoneChannel.isDefaultDialer); getDefaultSmsPackage can say
     * otherwise there, which left the "Set as default SMS app" card showing
     * after the user had said yes.
     */
    fun isDefault(context: Context): Boolean =
        org.unifiedhub.truly_device.DefaultRoles.isSmsApp(context)

    /**
     * One row per conversation, texts and MMS together, newest first. A
     * group conversation has several addresses. [offset] conversations
     * (emptied ones not counted) are skipped first, so a page at a time can
     * be read (2026-10-21).
     */
    fun threads(context: Context, limit: Int = 500, offset: Int = 0): List<Map<String, Any?>> {
        val resolver = context.contentResolver
        // Who each recipient id is.
        val canonical = HashMap<String, String>()
        resolver.query(Uri.parse("content://mms-sms/canonical-addresses"), null, null, null, null)?.use { cursor ->
            val id = cursor.getColumnIndex("_id")
            val address = cursor.getColumnIndex("address")
            while (cursor.moveToNext()) canonical[cursor.getString(id)] = cursor.getString(address) ?: ""
        }
        val unread = unreadByThread(context)
        // The list read from the top (the app opened or refreshed): texts
        // read elsewhere lose their notification, and the badge with it.
        if (offset == 0) tidyNotifications(context, unread)

        // Whether each conversation's newest message came in, for the SMS
        // settings' Nudges (unanswered texts); only the last two weeks are
        // looked at, which is all a nudge is for. MMS dates are seconds.
        val since = System.currentTimeMillis() - 14L * 24 * 60 * 60 * 1000
        val newest = HashMap<Long, Pair<Long, Boolean>>()
        resolver.query(
            Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms.THREAD_ID, Telephony.Sms.TYPE, Telephony.Sms.DATE),
            "${Telephony.Sms.DATE} > ?", arrayOf(since.toString()), "${Telephony.Sms.DATE} DESC",
        )?.use {
            while (it.moveToNext()) {
                newest.putIfAbsent(it.getLong(0), Pair(it.getLong(2), it.getInt(1) == Telephony.Sms.MESSAGE_TYPE_INBOX))
            }
        }
        resolver.query(
            Telephony.Mms.CONTENT_URI, arrayOf(Telephony.Mms.THREAD_ID, Telephony.Mms.MESSAGE_BOX, Telephony.Mms.DATE),
            "${Telephony.Mms.DATE} > ?", arrayOf((since / 1000).toString()), "${Telephony.Mms.DATE} DESC",
        )?.use {
            while (it.moveToNext()) {
                val at = it.getLong(2) * 1000
                val held = newest[it.getLong(0)]
                if (held == null || held.first < at) {
                    newest[it.getLong(0)] = Pair(at, it.getInt(1) == Telephony.Mms.MESSAGE_BOX_INBOX)
                }
            }
        }

        val deletedFrom = deletedFrom(context)
        val threads = mutableListOf<Map<String, Any?>>()
        resolver.query(
            Uri.parse("content://mms-sms/conversations?simple=true"),
            arrayOf("_id", "date", "message_count", "recipient_ids", "snippet", "has_attachment"),
            null,
            null,
            "date DESC",
        )?.use { cursor ->
            var skipped = 0
            while (cursor.moveToNext() && threads.size < limit) {
                if (cursor.getInt(2) == 0) continue // Emptied.
                if (skipped < offset) {
                    skipped++
                    continue
                }
                val thread = cursor.getLong(0)
                val addresses = (cursor.getString(3) ?: "").split(' ')
                    .mapNotNull { canonical[it.trim()] }.filter { it.isNotEmpty() }
                var snippet = cursor.getString(4).orEmpty()
                var date = cursor.getLong(1)
                var attachment = cursor.getInt(5) != 0
                // Android's row can outlive the message it describes: it kept
                // a deleted message's words and date (the user saw it,
                // 2026-11-04). A conversation deleted from, or a row newer
                // than any message the scan above found, is read for real.
                val seen = newest[thread]?.first
                if (thread in deletedFrom ||
                    (date > since && (seen == null || date - seen > STALE_AFTER))
                ) {
                    val real = messages(context, thread, 1).lastOrNull() ?: continue
                    date = real["date"] as Long
                    snippet = (real["body"] as? String).orEmpty()
                    attachment = true
                }
                threads.add(
                    mapOf(
                        "threadId" to thread,
                        "addresses" to addresses,
                        "names" to addresses.map { ContactNames.lookup(context, it) },
                        "snippet" to snippet.ifEmpty { if (attachment) "Picture or attachment" else "" },
                        "date" to date,
                        "unread" to (unread[thread] ?: 0),
                        // Null when its newest message is over two weeks old.
                        "lastIncoming" to newest[thread]?.second,
                    ),
                )
            }
        }
        // A corrected date may belong further down.
        return threads.sortedByDescending { it["date"] as Long }
    }

    /**
     * The newest [limit] texts of one conversation, oldest first; with
     * [before] (ms), only those older than it: the next page up, as the
     * conversation is scrolled back (the user asked, 2026-10-23: the SMS
     * app was slow, every message of a conversation read at once).
     */
    fun messages(
        context: Context,
        threadId: Long,
        limit: Int = 500,
        before: Long? = null,
    ): List<Map<String, Any?>> {
        val list = mutableListOf<Map<String, Any?>>()
        val where = if (before == null) "${Telephony.Sms.THREAD_ID} = ?"
        else "${Telephony.Sms.THREAD_ID} = ? AND ${Telephony.Sms.DATE} < ?"
        val args = if (before == null) arrayOf(threadId.toString())
        else arrayOf(threadId.toString(), before.toString())
        context.contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            arrayOf(
                Telephony.Sms._ID,
                Telephony.Sms.ADDRESS,
                Telephony.Sms.BODY,
                Telephony.Sms.DATE,
                Telephony.Sms.TYPE,
                Telephony.Sms.READ,
                Telephony.Sms.STATUS,
            ),
            where,
            args,
            "${Telephony.Sms.DATE} DESC",
        )?.use { cursor ->
            while (cursor.moveToNext() && list.size < limit) {
                list.add(
                    mapOf(
                        "id" to cursor.getLong(0),
                        "address" to (cursor.getString(1) ?: ""),
                        "body" to (cursor.getString(2) ?: ""),
                        "date" to cursor.getLong(3),
                        "status" to when (cursor.getInt(4)) {
                            Telephony.Sms.MESSAGE_TYPE_INBOX -> "received"
                            Telephony.Sms.MESSAGE_TYPE_SENT -> "sent"
                            Telephony.Sms.MESSAGE_TYPE_OUTBOX, Telephony.Sms.MESSAGE_TYPE_QUEUED -> "sending"
                            Telephony.Sms.MESSAGE_TYPE_FAILED -> "failed"
                            Telephony.Sms.MESSAGE_TYPE_DRAFT -> "draft"
                            else -> "sent"
                        },
                        "read" to (cursor.getInt(5) != 0),
                        // A delivery report's answer, when one was asked for.
                        "delivery" to when (cursor.getInt(6)) {
                            Telephony.Sms.STATUS_COMPLETE -> "delivered"
                            Telephony.Sms.STATUS_PENDING -> "pending"
                            Telephony.Sms.STATUS_FAILED -> "failed"
                            else -> null
                        },
                    ),
                )
            }
        }
        // Picture and group messages in the same conversation, in order.
        val merged = (list + MmsStore.messages(context, threadId, limit, before))
            .sortedByDescending { it["date"] as Long }
            .take(limit)
        return merged.reversed()
    }

    /**
     * The newest [limit] texts across every conversation, newest first, for
     * the Unified Hub Command Center's READ_SMS command (experimental;
     * services/device_commands.dart). Paged back by [before] (ms) and
     * [beforeId]: only texts older than [before], or as old with a lower
     * id, so two texts in the same millisecond are never skipped. [threadId]
     * keeps to one conversation. Texts only: picture and group messages
     * (MMS) keep their dates in seconds and would not page cleanly with them.
     */
    fun recent(context: Context, before: Long?, beforeId: Long?, threadId: Long?, limit: Int): List<Map<String, Any?>> {
        val where = mutableListOf<String>()
        val args = mutableListOf<String>()
        if (before != null) {
            where.add("(${Telephony.Sms.DATE} < ? OR (${Telephony.Sms.DATE} = ? AND ${Telephony.Sms._ID} < ?))")
            args.addAll(listOf(before.toString(), before.toString(), (beforeId ?: Long.MAX_VALUE).toString()))
        }
        if (threadId != null) {
            where.add("${Telephony.Sms.THREAD_ID} = ?")
            args.add(threadId.toString())
        }
        val list = mutableListOf<Map<String, Any?>>()
        context.contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            arrayOf(
                Telephony.Sms._ID,
                Telephony.Sms.THREAD_ID,
                Telephony.Sms.ADDRESS,
                Telephony.Sms.BODY,
                Telephony.Sms.DATE,
                Telephony.Sms.TYPE,
                Telephony.Sms.READ,
            ),
            where.joinToString(" AND ").ifEmpty { null },
            args.toTypedArray().ifEmpty { null },
            "${Telephony.Sms.DATE} DESC, ${Telephony.Sms._ID} DESC",
        )?.use { cursor ->
            while (cursor.moveToNext() && list.size < limit) {
                val address = cursor.getString(2) ?: ""
                list.add(
                    mapOf(
                        "id" to cursor.getLong(0),
                        "threadId" to cursor.getLong(1),
                        "address" to address,
                        "name" to ContactNames.lookup(context, address),
                        "body" to (cursor.getString(3) ?: ""),
                        "date" to cursor.getLong(4),
                        "status" to when (cursor.getInt(5)) {
                            Telephony.Sms.MESSAGE_TYPE_INBOX -> "received"
                            Telephony.Sms.MESSAGE_TYPE_SENT -> "sent"
                            Telephony.Sms.MESSAGE_TYPE_OUTBOX, Telephony.Sms.MESSAGE_TYPE_QUEUED -> "sending"
                            Telephony.Sms.MESSAGE_TYPE_FAILED -> "failed"
                            Telephony.Sms.MESSAGE_TYPE_DRAFT -> "draft"
                            else -> "sent"
                        },
                        "read" to (cursor.getInt(6) != 0),
                    ),
                )
            }
        }
        return list
    }

    /**
     * The conversations with [text] in any text or picture message's words
     * (the Hub's search, "Contents"). The providers' LIKE ignores case for
     * A to Z.
     */
    fun search(context: Context, text: String, limit: Int = 500): List<Long> {
        val q = text.trim()
        if (q.isEmpty()) return emptyList()
        val like = "%" + q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
        val threads = LinkedHashSet<Long>()
        context.contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            arrayOf(Telephony.Sms.THREAD_ID),
            "${Telephony.Sms.BODY} LIKE ? ESCAPE '\\'",
            arrayOf(like),
            "${Telephony.Sms.DATE} DESC",
        )?.use { c ->
            while (c.moveToNext() && threads.size < limit) threads.add(c.getLong(0))
        }
        // Picture and group messages keep their words in a text/plain part.
        val mms = LinkedHashSet<Long>()
        try {
            context.contentResolver.query(
                Uri.parse("content://mms/part"),
                arrayOf("mid"),
                "ct = 'text/plain' AND text LIKE ? ESCAPE '\\'",
                arrayOf(like),
                null,
            )?.use { c ->
                while (c.moveToNext() && mms.size < limit) mms.add(c.getLong(0))
            }
            for (chunk in mms.chunked(200)) {
                context.contentResolver.query(
                    Telephony.Mms.CONTENT_URI,
                    arrayOf(Telephony.Mms.THREAD_ID),
                    "${Telephony.Mms._ID} IN (${chunk.joinToString(",")})",
                    null,
                    null,
                )?.use { c ->
                    while (c.moveToNext()) threads.add(c.getLong(0))
                }
            }
        } catch (e: Exception) {
            // Some phones keep MMS parts elsewhere: texts alone, then.
        }
        return threads.toList()
    }

    /** The conversation with [addresses] (several: a group), made if there is none yet. */
    fun threadFor(context: Context, addresses: List<String>): Long =
        if (addresses.size == 1) Telephony.Threads.getOrCreateThreadId(context, addresses[0])
        else Telephony.Threads.getOrCreateThreadId(context, addresses.toSet())

    /**
     * Every SIM's SmsManager for [subscription], or the default one. Public
     * since 2026-12-21: truly_cloud_text's CloudTextSms sends with it.
     */
    @Suppress("DEPRECATION")
    fun smsManager(context: Context, subscription: Int?): SmsManager {
        val id = subscription ?: SubscriptionManager.getDefaultSmsSubscriptionId()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val manager = context.getSystemService(SmsManager::class.java)
            if (id != SubscriptionManager.INVALID_SUBSCRIPTION_ID) manager.createForSubscriptionId(id) else manager
        } else if (id != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
            SmsManager.getSmsManagerForSubscriptionId(id)
        } else {
            SmsManager.getDefault()
        }
    }

    /**
     * Sends [body] to [address]. Several numbers (separated by commas or
     * semicolons) are a group, which goes as one MMS to all of them. As the
     * default app, files it in the outbox first and moves it to sent or
     * failed when the radio answers ([SmsSentReceiver]).
     */
    fun send(context: Context, address: String, body: String) {
        // Only as the default SMS app (Google Play's SMS policy, 2026-10-29):
        // a ban notice or reminder due after the role went elsewhere stays.
        if (!isDefault(context)) {
            Log.w("SmsStore", "send: not the default SMS app; not sent")
            return
        }
        val recipients = address.split(',', ';').map { it.trim() }.filter { it.isNotEmpty() }
        if (recipients.size > 1) {
            MmsStore.send(context, recipients, body, emptyList())
            return
        }
        val manager = smsManager(context, null)
        val filing = isDefault(context)
        // "Get SMS delivery reports" (the SMS settings): the network says
        // when each text reached the phone ([SmsDeliveredReceiver]).
        val reports = deliveryReports(context)
        for (to in recipients) {
            val row = if (filing) {
                context.contentResolver.insert(
                    Telephony.Sms.Outbox.CONTENT_URI,
                    ContentValues().apply {
                        put(Telephony.Sms.ADDRESS, to)
                        put(Telephony.Sms.BODY, body)
                        put(Telephony.Sms.DATE, System.currentTimeMillis())
                        put(Telephony.Sms.READ, 1)
                        put(Telephony.Sms.SEEN, 1)
                        if (reports) put(Telephony.Sms.STATUS, Telephony.Sms.STATUS_PENDING)
                    },
                )
            } else {
                null
            }
            val parts = manager.divideMessage(body)
            val code = row?.lastPathSegment?.toIntOrNull() ?: 0
            // The reports go on the foreground broadcast queue (the user saw
            // a text stay "Sending..." for five minutes, 2026-10-26): on the
            // background one a manifest receiver waits behind every other
            // app's broadcasts.
            val sent = PendingIntent.getBroadcast(
                context,
                code,
                Intent(context, SmsSentReceiver::class.java).setData(row)
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            // Only the last part reports: the text is sent when all of it is.
            val intents = ArrayList<PendingIntent?>(parts.map { null })
            intents[intents.size - 1] = sent
            // The report comes back with the network's answer ("pdu") filled
            // in by Android, so its intent must let extras be added.
            val deliveries = if (reports && row != null) {
                ArrayList<PendingIntent?>(parts.map { null }).also {
                    it[it.size - 1] = PendingIntent.getBroadcast(
                        context,
                        code,
                        Intent(context, SmsDeliveredReceiver::class.java).setData(row)
                            .addFlags(Intent.FLAG_RECEIVER_FOREGROUND),
                        PendingIntent.FLAG_UPDATE_CURRENT or
                            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0),
                    )
                }
            } else {
                null
            }
            manager.sendMultipartTextMessage(to, null, parts, intents, deliveries)
        }
        changed(context, mapOf("kind" to "changed"))
    }

    // ------------------------------------------------------------ settings

    private const val SETTINGS = "sms_settings"
    private const val DELIVERY_REPORTS = "deliveryReports"

    /**
     * The SMS settings the phone's side acts on, told by Dart
     * (services/sms_settings.dart) whenever they change, and kept here so
     * a reply from a notification or a declined call honours them too.
     */
    fun setSettings(context: Context, deliveryReports: Boolean) {
        context.applicationContext.getSharedPreferences(SETTINGS, Context.MODE_PRIVATE)
            .edit().putBoolean(DELIVERY_REPORTS, deliveryReports).apply()
    }

    private fun deliveryReports(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(SETTINGS, Context.MODE_PRIVATE)
            // On unless turned off (the user asked, 2026-10-27).
            .getBoolean(DELIVERY_REPORTS, true)

    // ---------------------------------------------------------- birthdays

    /**
     * Contacts whose birthday is today, with a number to text them on:
     * `{name, number}`, for the SMS place's birthday reminders. Needs
     * READ_CONTACTS. A birthday is kept as "YYYY-MM-DD", "--MM-DD" (no
     * year) or "YYYYMMDD"; any other form is skipped.
     */
    fun birthdaysToday(context: Context): List<Map<String, Any?>> {
        val now = java.util.Calendar.getInstance()
        val month = now.get(java.util.Calendar.MONTH) + 1
        val day = now.get(java.util.Calendar.DAY_OF_MONTH)
        val event = ContactsContract.CommonDataKinds.Event.CONTENT_ITEM_TYPE
        val names = LinkedHashMap<Long, String>()
        context.contentResolver.query(
            ContactsContract.Data.CONTENT_URI,
            arrayOf(
                ContactsContract.Data.CONTACT_ID,
                ContactsContract.Data.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Event.START_DATE,
            ),
            "${ContactsContract.Data.MIMETYPE} = ? AND ${ContactsContract.CommonDataKinds.Event.TYPE} = ?",
            arrayOf(event, ContactsContract.CommonDataKinds.Event.TYPE_BIRTHDAY.toString()),
            null,
        )?.use { c ->
            while (c.moveToNext()) {
                val date = c.getString(2)?.trim().orEmpty()
                val found = Regex("""^(?:\d{4}|-)-(\d{1,2})-(\d{1,2})""").find(date)
                    ?: Regex("""^\d{4}(\d{2})(\d{2})$""").find(date)
                    ?: continue
                val (m, d) = found.destructured
                if (m.toInt() == month && d.toInt() == day) names[c.getLong(0)] = c.getString(1).orEmpty()
            }
        }
        if (names.isEmpty()) return emptyList()
        // Each one's number: a mobile one first.
        val numbers = HashMap<Long, String>()
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
                ContactsContract.CommonDataKinds.Phone.TYPE,
            ),
            "${ContactsContract.CommonDataKinds.Phone.CONTACT_ID} IN (${names.keys.joinToString(",")})",
            null,
            null,
        )?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val number = c.getString(1)?.trim().orEmpty()
                if (number.isEmpty()) continue
                val mobile = c.getInt(2) == ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE
                if (id !in numbers || mobile) numbers[id] = number
            }
        }
        return names.mapNotNull { (id, name) ->
            numbers[id]?.let { mapOf("contactId" to id, "name" to name, "number" to it) }
        }
    }

    /**
     * Every text since [since] (ms) that came in or went out, as
     * [address, date, incoming, characters]: the Hub's Monthly Summary
     * (the user asked, 2026-10-07). Texts only; picture messages are left
     * out.
     */
    fun totals(context: Context, since: Long): List<List<Any>> {
        val rows = mutableListOf<List<Any>>()
        context.contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.DATE, Telephony.Sms.TYPE, Telephony.Sms.BODY),
            "${Telephony.Sms.DATE} >= ? AND ${Telephony.Sms.TYPE} IN (?, ?)",
            arrayOf(
                since.toString(),
                Telephony.Sms.MESSAGE_TYPE_INBOX.toString(),
                Telephony.Sms.MESSAGE_TYPE_SENT.toString(),
            ),
            null,
        )?.use { c ->
            while (c.moveToNext()) {
                val body = c.getString(3) ?: ""
                rows.add(
                    listOf(
                        c.getString(0) ?: "",
                        c.getLong(1),
                        c.getInt(2) == Telephony.Sms.MESSAGE_TYPE_INBOX,
                        body.codePointCount(0, body.length),
                    ),
                )
            }
        }
        return rows
    }

    // ------------------------------------------------------------ blocking

    /**
     * Blocks [address] in Android's own blocked numbers, which every app
     * shares and the phone itself honours (Spam protection's Block). Only
     * the default SMS or phone app may; false otherwise.
     */
    fun block(context: Context, address: String): Boolean {
        if (address.isBlank()) return false
        return try {
            if (!BlockedNumberContract.canCurrentUserBlockNumbers(context)) return false
            context.contentResolver.insert(
                BlockedNumberContract.BlockedNumbers.CONTENT_URI,
                ContentValues().apply {
                    put(BlockedNumberContract.BlockedNumbers.COLUMN_ORIGINAL_NUMBER, address)
                },
            ) != null
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Every number in Android's own blocked numbers, as entered, for the
     * session's contact list (the user asked, 2026-10-07). Only the default
     * SMS or phone app may read them; empty otherwise.
     */
    fun blockedNumbers(context: Context): List<String> {
        return try {
            if (!BlockedNumberContract.canCurrentUserBlockNumbers(context)) return emptyList()
            val out = mutableListOf<String>()
            context.contentResolver.query(
                BlockedNumberContract.BlockedNumbers.CONTENT_URI,
                arrayOf(BlockedNumberContract.BlockedNumbers.COLUMN_ORIGINAL_NUMBER),
                null, null, null,
            )?.use { c ->
                while (c.moveToNext()) {
                    c.getString(0)?.takeIf { it.isNotBlank() }?.let(out::add)
                }
            }
            out
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Each conversation's unread texts and MMS, by thread id. */
    private fun unreadByThread(context: Context): Map<Long, Int> {
        val resolver = context.contentResolver
        val unread = HashMap<Long, Int>()
        resolver.query(
            Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms.THREAD_ID),
            "${Telephony.Sms.READ} = 0 AND ${Telephony.Sms.TYPE} = ${Telephony.Sms.MESSAGE_TYPE_INBOX}", null, null,
        )?.use { while (it.moveToNext()) unread.merge(it.getLong(0), 1, Int::plus) }
        try {
            resolver.query(
                Telephony.Mms.CONTENT_URI, arrayOf(Telephony.Mms.THREAD_ID),
                "${Telephony.Mms.READ} = 0 AND ${Telephony.Mms.MESSAGE_BOX} = ${Telephony.Mms.MESSAGE_BOX_INBOX}", null, null,
            )?.use { while (it.moveToNext()) unread.merge(it.getLong(0), 1, Int::plus) }
        } catch (e: Exception) {
            // A provider that will not have it: the texts are counted still.
        }
        return unread
    }

    /**
     * A new text's notification (notifyArrived: id = the thread, on a text
     * channel) taken away once that conversation has nothing unread, e.g.
     * read in the Hub, another texting app or a notification's Reply, where
     * [markRead] did not run here (the Home Screen kept its badge,
     * 2026-11-22). Unread conversations keep theirs until opened.
     */
    fun tidyNotifications(context: Context, unread: Map<Long, Int> = unreadByThread(context)) {
        if (!isDefault(context)) return
        SeenNotifications.cancelWhere(context) { n ->
            n.tag == null &&
                (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || n.notification.channelId.startsWith(CHANNEL)) &&
                n.notification.category == NotificationCompat.CATEGORY_MESSAGE &&
                (unread[n.id.toLong()] ?: 0) == 0
        }
    }

    fun markRead(context: Context, threadId: Long) {
        if (!isDefault(context)) return
        context.contentResolver.update(
            Telephony.Sms.CONTENT_URI,
            ContentValues().apply {
                put(Telephony.Sms.READ, 1)
                put(Telephony.Sms.SEEN, 1)
            },
            "${Telephony.Sms.THREAD_ID} = ? AND ${Telephony.Sms.READ} = 0",
            arrayOf(threadId.toString()),
        )
        // Its pictures and group texts (MMS) too: the unread count counts
        // them, and they stayed unread (2026-10-20).
        try {
            context.contentResolver.update(
                Telephony.Mms.CONTENT_URI,
                ContentValues().apply {
                    put(Telephony.Mms.READ, 1)
                    put(Telephony.Mms.SEEN, 1)
                },
                "${Telephony.Mms.THREAD_ID} = ? AND ${Telephony.Mms.READ} = 0",
                arrayOf(threadId.toString()),
            )
        } catch (e: Exception) {
            // A provider that will not have it: the texts are read still.
        }
        notifications(context)?.cancel(threadId.toInt())
        // Read: texts held by an unread limit may come in now (QuietRules.kt).
        HeldSms.release(context)
    }

    /**
     * One text read: "Click to acknowledge" on a text from someone with an
     * Unseen Limit (the user asked, 2026-10-05), where opening the
     * conversation no longer reads them all.
     */
    fun markMessageRead(context: Context, id: Long) {
        if (!isDefault(context)) return
        context.contentResolver.update(
            Telephony.Sms.CONTENT_URI,
            ContentValues().apply {
                put(Telephony.Sms.READ, 1)
                put(Telephony.Sms.SEEN, 1)
            },
            "${Telephony.Sms._ID} = ?",
            arrayOf(id.toString()),
        )
        // One fewer unread: a text held by the unread limit may come in now.
        HeldSms.release(context)
    }

    /**
     * How many texts came in after [since] (milliseconds): the SMS icon's
     * red badge, counting what arrived since the SMS place was last opened
     * (the user asked, 2026-10-07). Picture messages count too.
     */
    fun receivedSince(context: Context, since: Long): Int {
        var count = 0
        context.contentResolver.query(
            Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms._ID),
            "${Telephony.Sms.TYPE} = ${Telephony.Sms.MESSAGE_TYPE_INBOX} AND ${Telephony.Sms.DATE} > ?",
            arrayOf(since.toString()), null,
        )?.use { count += it.count }
        // MMS dates are in seconds.
        context.contentResolver.query(
            Telephony.Mms.CONTENT_URI, arrayOf(Telephony.Mms._ID),
            "${Telephony.Mms.MESSAGE_BOX} = ${Telephony.Mms.MESSAGE_BOX_INBOX} AND ${Telephony.Mms.DATE} > ?",
            arrayOf((since / 1000).toString()), null,
        )?.use { count += it.count }
        return count
    }

    fun deleteThread(context: Context, threadId: Long): Boolean {
        if (!isDefault(context)) return false
        // The conversation itself, so its MMS go with its texts: only the SMS
        // table was emptied, and the pictures stayed (2026-11-04).
        context.contentResolver.delete(
            ContentUris.withAppendedId(Telephony.Threads.CONTENT_URI, threadId),
            null,
            null,
        )
        changed(context, mapOf("kind" to "changed"))
        return true
    }

    /**
     * Deletes one message from a conversation (the user asked, 2026-11-04): a
     * text by its id, an MMS by its negative id, as [messages] lists them.
     * False when this is not the default SMS app, or nothing was deleted.
     */
    fun deleteMessage(context: Context, id: Long): Boolean {
        if (id == 0L || !isDefault(context)) return false
        val uri = if (id < 0) {
            ContentUris.withAppendedId(Telephony.Mms.CONTENT_URI, -id)
        } else {
            ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, id)
        }
        val thread = context.contentResolver.query(
            uri, arrayOf(Telephony.Sms.THREAD_ID), null, null, null,
        )?.use { if (it.moveToFirst()) it.getLong(0) else null }
        val gone = context.contentResolver.delete(uri, null, null) > 0
        if (gone) {
            if (thread != null) rememberDeletedFrom(context, thread)
            changed(context, mapOf("kind" to "changed"))
        }
        return gone
    }

    /** How far Android's row may be ahead of a conversation's newest message before it is doubted. */
    private const val STALE_AFTER = 5L * 60 * 1000

    private const val DELETED_FROM = "deleted_from"
    private const val DELETED_FROM_KEPT = 200

    /** The conversations a message was deleted from, whose row [threads] does not trust. */
    private fun deletedFrom(context: Context): Set<Long> =
        context.applicationContext.getSharedPreferences(SETTINGS, Context.MODE_PRIVATE)
            .getStringSet(DELETED_FROM, null).orEmpty()
            .mapNotNull { it.toLongOrNull() }.toSet()

    private fun rememberDeletedFrom(context: Context, thread: Long) {
        val kept = (deletedFrom(context) + thread).toList().takeLast(DELETED_FROM_KEPT)
        context.applicationContext.getSharedPreferences(SETTINGS, Context.MODE_PRIVATE)
            .edit().putStringSet(DELETED_FROM, kept.map { it.toString() }.toSet()).apply()
    }

    // --------------------------------------------------------- notifications

    private fun notifications(context: Context): NotificationManager? =
        context.getSystemService(NotificationManager::class.java)?.also { manager ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                manager.getNotificationChannel(CHANNEL) == null
            ) {
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Text messages", NotificationManager.IMPORTANCE_HIGH),
                )
            }
        }

    /**
     * The channel a text from someone sounds on: the usual one for no
     * [tone] (the phone's default sound), a silent one for "none", else
     * one for that sound's uri. A channel's sound cannot change once made,
     * so each sound chosen on someone's contact card (their SMS sound, the
     * user asked, 2026-10-15; QuietRules.soundFor) has a channel of its
     * own, made the first time it sounds, as TrulyCallRinger.kt does for
     * calls.
     */
    private fun channelFor(manager: NotificationManager, tone: String?): String {
        if (tone.isNullOrEmpty() || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return CHANNEL
        val (id, chosen, label) = if (tone == "none") {
            Triple(CHANNEL + "_silent", null, "Text messages (silenced)")
        } else {
            val uri = try {
                Uri.parse(tone)
            } catch (e: Exception) {
                return CHANNEL
            }
            Triple(CHANNEL + "_" + Integer.toHexString(tone.hashCode()), uri, "Text messages (chosen sound)")
        }
        if (manager.getNotificationChannel(id) == null) {
            manager.createNotificationChannel(
                NotificationChannel(id, label, NotificationManager.IMPORTANCE_HIGH).apply {
                    if (chosen == null) {
                        setSound(null, null)
                        enableVibration(false)
                    } else {
                        setSound(
                            chosen,
                            android.media.AudioAttributes.Builder()
                                .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION)
                                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build(),
                        )
                    }
                },
            )
        }
        return id
    }

    /**
     * The channel of texts silenced for a while (TimedRules.kt, the user
     * asked, 2026-12-18): in the shade, but no sound, no vibration and no
     * pop-up.
     */
    private fun quietChannel(manager: NotificationManager): String {
        val id = CHANNEL + "_quiet"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && manager.getNotificationChannel(id) == null) {
            manager.createNotificationChannel(
                NotificationChannel(id, "Text messages (silenced for now)", NotificationManager.IMPORTANCE_LOW).apply {
                    setSound(null, null)
                    enableVibration(false)
                },
            )
        }
        return id
    }

    /**
     * A text or MMS from [sender] arrived in the conversation with [people]
     * (more than one: a group): a notification that opens it, with Reply.
     * It sounds as [sender]'s SMS sound says, when one was chosen on their
     * contact card.
     */
    fun notifyArrived(context: Context, threadId: Long, people: List<String>, sender: String, body: String) {
        // Do Not Disturb, or No Messages (Global): filed, not announced
        // (QuietRules.kt).
        if (QuietRules.silent(context)) return
        val manager = notifications(context) ?: return
        val from = ContactNames.lookup(context, sender) ?: sender
        val who = if (people.size > 1) {
            val names = people.map { ContactNames.lookup(context, it) ?: it }
            "$from in ${names.joinToString(", ")}"
        } else {
            from
        }
        val address = people.joinToString(",")
        val open = PendingIntent.getActivity(
            context,
            threadId.toInt(),
            TrulyTelephonyPlugin.launchIntent(context)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_THREAD_ADDRESS, address)
                .putExtra(EXTRA_THREAD_ID, threadId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val reply = PendingIntent.getBroadcast(
            context,
            threadId.toInt(),
            Intent(context, SmsReplyReceiver::class.java)
                .putExtra(EXTRA_THREAD_ADDRESS, address)
                .putExtra("threadId", threadId),
            // Mutable: the typed reply is added to it.
            PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0),
        )
        // Silenced for a while, theirs or everyone's (TimedRules.kt,
        // 2026-12-18): kept in the shade, with no sound and no pop-up. A
        // rule past its end is ignored here even if no app ran since.
        val quiet = TimedRules.textRule(context, sender) != null
        val channel = if (quiet) {
            quietChannel(manager)
        } else {
            channelFor(manager, QuietRules.soundFor(context, sender, "sms"))
        }
        val notification = NotificationCompat.Builder(context, channel)
            .setSmallIcon(android.R.drawable.sym_action_chat)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(if (quiet) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_HIGH)
            .setSilent(quiet)
            .setContentTitle(who)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(open)
            // An Open button as well as the tap (the user asked, 2026-10-09).
            .addAction(0, "Open", open)
            .addAction(
                NotificationCompat.Action.Builder(0, "Reply", reply)
                    .addRemoteInput(RemoteInput.Builder(EXTRA_REPLY).setLabel("Reply").build())
                    .build(),
            )
            .build()
        try {
            manager.notify(threadId.toInt(), notification)
        } catch (e: SecurityException) {
            // Notifications not allowed: the text is filed all the same.
        }
    }
}

/** A text arriving, handed only to the default SMS app. */
class SmsDeliverReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_DELIVER_ACTION) return
        val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        val subscription = intent.getIntExtra("subscription", SubscriptionManager.INVALID_SUBSCRIPTION_ID)
        // Held texts whose time has come go in first, so order is kept.
        HeldSms.release(context)
        // A long text arrives in parts, which may be from more than one sender.
        for ((address, pieces) in parts.filterNotNull().groupBy { it.displayOriginatingAddress ?: "" }) {
            val body = pieces.joinToString("") { it.displayMessageBody ?: "" }
            // Blocked or hidden (truly_hide_block's gate, 2026-11-16): kept by
            // the gate, never filed or notified, and nothing else acted on
            // (no notify words, no automatic replies): nothing gives away
            // that it arrived.
            if (IncomingGates.text(context, address, body, System.currentTimeMillis()) != null) {
                SmsStore.changed(context, mapOf("kind" to "hidden", "address" to address))
                continue
            }
            // "STOP" to a throttle notice: no more of them (QuietRules.kt).
            QuietRules.takeStop(context, address, body)
            // A banned contact's notify words, and the reply to come (ContactBans.kt).
            ContactBans.onIncoming(context, address, body)
            // The answer to an "On the phone" text: a call-back reminder (CallbackOffers.kt).
            CallbackOffers.onIncoming(context, address, body)
            // Silenced for a while (theirs or everyone's): one reply per
            // sender each time it is turned on (TimedRules.kt, 2026-12-18).
            TimedRules.onText(context, address, body)
            // No Messages (Global), or their Throttle or unread limit: kept
            // on the phone until it may come in (QuietRules.kt).
            val reason = HeldSms.reasonToHold(context, address)
            if (reason != null) {
                HeldSms.hold(
                    context, address, body, System.currentTimeMillis(),
                    pieces.first().timestampMillis, subscription, reason,
                )
                // Throttled: they are told, when that is on (2026-10-05).
                if (reason == "throttle") QuietRules.noticeThrottled(context, address)
                // Not Receiving SMS Messages: asked to call instead (2026-10-15).
                QuietRules.replyNoSms(context, address, body)
                SmsStore.changed(context, mapOf("kind" to "held", "address" to address))
                continue
            }
            val row = context.contentResolver.insert(
                Telephony.Sms.Inbox.CONTENT_URI,
                ContentValues().apply {
                    put(Telephony.Sms.ADDRESS, address)
                    put(Telephony.Sms.BODY, body)
                    put(Telephony.Sms.DATE, System.currentTimeMillis())
                    put(Telephony.Sms.DATE_SENT, pieces.first().timestampMillis)
                    put(Telephony.Sms.READ, 0)
                    put(Telephony.Sms.SEEN, 0)
                    if (subscription != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                        put(Telephony.Sms.SUBSCRIPTION_ID, subscription)
                    }
                },
            )
            val threadId = row?.let { threadOf(context, it) } ?: SmsStore.threadFor(context, listOf(address))
            SmsStore.notifyArrived(context, threadId, listOf(address), address, body)
            SmsStore.changed(
                context,
                mapOf("kind" to "received", "threadId" to threadId, "address" to address, "body" to body),
            )
        }
    }

    private fun threadOf(context: Context, row: Uri): Long? =
        context.contentResolver.query(row, arrayOf(Telephony.Sms.THREAD_ID), null, null, null)
            ?.use { if (it.moveToFirst()) it.getLong(0) else null }
}

/** The radio's answer to a text this app sent: moves it to sent or failed. */
class SmsSentReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val row = intent.data ?: return
        val ok = resultCode == android.app.Activity.RESULT_OK
        try {
            context.contentResolver.update(
                row,
                ContentValues().apply {
                    put(
                        Telephony.Sms.TYPE,
                        if (ok) Telephony.Sms.MESSAGE_TYPE_SENT else Telephony.Sms.MESSAGE_TYPE_FAILED,
                    )
                },
                null,
                null,
            )
        } catch (e: Exception) {
            // No longer the default app: Android keeps its own record.
        }
        SmsStore.changed(context, mapOf("kind" to "changed"))
    }
}

/**
 * The network's delivery report for a text this app sent with "Get SMS
 * delivery reports" on: marks it delivered, still pending, or failed.
 */
class SmsDeliveredReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val row = intent.data ?: return
        val pdu = intent.getByteArrayExtra("pdu")
        val format = intent.getStringExtra("format")
        val report = try {
            pdu?.let { android.telephony.SmsMessage.createFromPdu(it, format) }
        } catch (e: Exception) {
            null
        }
        val status = when {
            report == null -> Telephony.Sms.STATUS_COMPLETE
            // CDMA packs an error class and a status code into the value.
            format == "3gpp2" -> {
                val errorClass = (report.status shr 24) and 0x03
                val code = (report.status shr 16) and 0x3f
                when {
                    errorClass == 0 && code == 0x02 -> Telephony.Sms.STATUS_COMPLETE
                    errorClass == 0 || errorClass == 2 -> Telephony.Sms.STATUS_PENDING
                    else -> Telephony.Sms.STATUS_FAILED
                }
            }
            // GSM's TP-Status: 0 to 31 delivered, 32 to 63 still trying.
            report.status >= Telephony.Sms.STATUS_FAILED -> Telephony.Sms.STATUS_FAILED
            report.status >= Telephony.Sms.STATUS_PENDING -> Telephony.Sms.STATUS_PENDING
            else -> Telephony.Sms.STATUS_COMPLETE
        }
        try {
            context.contentResolver.update(
                row,
                ContentValues().apply { put(Telephony.Sms.STATUS, status) },
                null,
                null,
            )
        } catch (e: Exception) {
            // No longer the default app: the report has nowhere to go.
        }
        SmsStore.changed(context, mapOf("kind" to "changed"))
    }
}

/** Reply typed into a text's notification. */
class SmsReplyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val address = intent.getStringExtra(SmsStore.EXTRA_THREAD_ADDRESS) ?: return
        val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(SmsStore.EXTRA_REPLY)
            ?.toString()?.trim().orEmpty()
        val threadId = intent.getLongExtra("threadId", 0)
        try {
            if (text.isNotEmpty()) SmsStore.send(context, address, text)
        } catch (e: Exception) {
            // No SIM or no signal: the text is filed as failed, or not at all.
        }
        SmsStore.markRead(context, threadId)
    }
}

/**
 * "Respond via message": the quick replies offered when turning down a
 * call. Android sends them through the default SMS app, with no screen.
 */
class HeadlessSmsSendService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val text = intent?.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
        val address = intent?.data?.schemeSpecificPart?.substringBefore('?').orEmpty()
        if (intent?.action == "android.intent.action.RESPOND_VIA_MESSAGE" &&
            text.isNotEmpty() && address.isNotEmpty()
        ) {
            try {
                SmsStore.send(this, address, text)
            } catch (e: Exception) {
                // No SIM, or not allowed: nothing to tell anyone from here.
            }
        }
        stopSelf(startId)
        return START_NOT_STICKY
    }
}
