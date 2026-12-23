package org.unifiedhub.truly_telephony

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.provider.Telephony
import android.telephony.PhoneNumberUtils
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import android.media.ExifInterface
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Serves the MMS files the phone's MMS service reads (a message to send) and
 * writes (a message downloaded). Its own class so its authority cannot clash
 * with the plugins' FileProviders when the manifests merge.
 */
class MmsFileProvider : FileProvider()

/**
 * Picture and group messages (MMS), for the default SMS app.
 *
 * Arriving: the carrier's push says one is waiting ([MmsPushReceiver]); it
 * is downloaded by Android's MMS service into a file here
 * ([MmsDownloadedReceiver]), read with [MmsPdu], filed in the phone's MMS
 * store with its parts, and the carrier told it was fetched.
 *
 * Sending: pictures are shrunk to the carrier's size limit, the message is
 * written as an m-send-req, filed in the outbox and handed to Android's MMS
 * service; [MmsSentReceiver] moves it to sent or failed.
 */
object MmsStore {
    private const val TAG = "MmsStore"
    private const val FAILED_NOTIFICATION = 7321

    // Address types in the MMS store (PduHeaders).
    private const val ADDR_FROM = 137
    private const val ADDR_TO = 151
    private const val ADDR_CC = 130

    private fun authority(context: Context) = "${context.packageName}.mmsfiles"

    private fun folder(context: Context) = File(context.cacheDir, "mms").apply { mkdirs() }

    @Suppress("DEPRECATION")
    fun smsManager(context: Context, subscription: Int): SmsManager {
        val id = if (subscription != SubscriptionManager.INVALID_SUBSCRIPTION_ID) subscription
        else SubscriptionManager.getDefaultSmsSubscriptionId()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val manager = context.getSystemService(SmsManager::class.java)
            if (id != SubscriptionManager.INVALID_SUBSCRIPTION_ID) manager.createForSubscriptionId(id) else manager
        } else if (id != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
            SmsManager.getSmsManagerForSubscriptionId(id)
        } else {
            SmsManager.getDefault()
        }
    }

    /** This phone's own numbers, when Android will say (group messages leave them out). */
    fun ownNumbers(context: Context): List<String> = try {
        val subscriptions = context.getSystemService(SubscriptionManager::class.java)
        subscriptions?.activeSubscriptionInfoList.orEmpty().mapNotNull { info ->
            val number = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                subscriptions!!.getPhoneNumber(info.subscriptionId)
            } else {
                @Suppress("DEPRECATION")
                info.number
            }
            number?.takeIf { it.isNotBlank() }
        }
    } catch (e: Exception) {
        emptyList() // Not allowed to read the phone's numbers.
    }

    private fun isOwn(number: String, own: List<String>) =
        own.any { PhoneNumberUtils.compare(it, number) }

    // --------------------------------------------------------------- arriving

    /** The push that a message is waiting: fetch it. */
    fun pushed(context: Context, intent: Intent) {
        val data = intent.getByteArrayExtra("data") ?: return
        val notice = try {
            MmsPdu.parse(data)
        } catch (e: Exception) {
            Log.w(TAG, "unreadable push", e)
            return
        }
        if (notice.type != MmsPdu.NOTIFICATION_IND) return
        val location = notice.contentLocation ?: return
        val subscription = intent.getIntExtra("subscription", SubscriptionManager.INVALID_SUBSCRIPTION_ID)
        download(context, location, notice.transactionId ?: "", subscription, notice.from)
    }

    fun download(context: Context, location: String, transactionId: String, subscription: Int, from: String?) {
        val file = File(folder(context), "in-${System.currentTimeMillis()}.pdu")
        val uri = FileProvider.getUriForFile(context, authority(context), file)
        val done = PendingIntent.getBroadcast(
            context,
            file.name.hashCode(),
            Intent(context, MmsDownloadedReceiver::class.java)
                .putExtra("file", file.absolutePath)
                .putExtra("location", location)
                .putExtra("transactionId", transactionId)
                .putExtra("subscription", subscription)
                .putExtra("from", from),
            PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0),
        )
        try {
            smsManager(context, subscription).downloadMultimediaMessage(context, location, uri, null, done)
        } catch (e: Exception) {
            Log.w(TAG, "download refused", e)
            downloadFailed(context, location, transactionId, subscription, from)
        }
    }

    /** Android's MMS service finished downloading (or gave up). */
    fun downloaded(context: Context, intent: Intent, ok: Boolean) {
        val file = File(intent.getStringExtra("file") ?: return)
        val location = intent.getStringExtra("location") ?: ""
        val transactionId = intent.getStringExtra("transactionId") ?: ""
        val subscription = intent.getIntExtra("subscription", SubscriptionManager.INVALID_SUBSCRIPTION_ID)
        val from = intent.getStringExtra("from")
        try {
            val pdu = if (ok && file.exists()) file.readBytes() else null
            val message = pdu?.takeIf { it.isNotEmpty() }?.let { MmsPdu.parse(it) }
            if (message == null || message.type != MmsPdu.RETRIEVE_CONF) {
                downloadFailed(context, location, transactionId, subscription, from)
                return
            }
            val stored = file(context, message, location, subscription)
            if (stored != null) {
                val (threadId, addresses) = stored
                val sender = message.from ?: ""
                SmsStore.notifyArrived(context, threadId, addresses, sender, summary(message))
                SmsStore.changed(
                    context,
                    mapOf("kind" to "received", "threadId" to threadId, "address" to sender, "body" to summary(message)),
                )
            }
            if (transactionId.isNotEmpty()) acknowledge(context, transactionId, subscription)
        } catch (e: Exception) {
            Log.w(TAG, "could not file a downloaded message", e)
            downloadFailed(context, location, transactionId, subscription, from)
        } finally {
            file.delete()
        }
    }

    /** What a notification says for [message]: its words, or what it carries. */
    private fun summary(message: MmsPdu.Message): String {
        val words = message.parts.filter { it.isText }.joinToString("\n") { it.text() }.trim()
        if (words.isNotEmpty()) return words
        val media = message.parts.firstOrNull { !it.isSmil }?.contentType ?: ""
        return when {
            media.startsWith("image/") -> "Picture"
            media.startsWith("video/") -> "Video"
            media.startsWith("audio/") -> "Audio"
            media.contains("vcard", true) -> "Contact card"
            else -> message.subject ?: "Multimedia message"
        }
    }

    private fun downloadFailed(context: Context, location: String, transactionId: String, subscription: Int, from: String?) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        ensureChannel(manager)
        val retry = PendingIntent.getBroadcast(
            context,
            location.hashCode(),
            Intent(context, MmsRetryReceiver::class.java)
                .putExtra("location", location)
                .putExtra("transactionId", transactionId)
                .putExtra("subscription", subscription)
                .putExtra("from", from),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val who = from?.let { ContactNames.lookup(context, it) ?: it }
        // A tap opens the conversation with them (the user asked,
        // 2026-10-08); with no sender, the app.
        val open = PendingIntent.getActivity(
            context,
            location.hashCode(),
            TrulyTelephonyPlugin.launchIntent(context)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .apply { if (!from.isNullOrBlank()) putExtra(SmsStore.EXTRA_THREAD_ADDRESS, from) },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        try {
            manager.notify(
                FAILED_NOTIFICATION + location.hashCode() % 1000,
                NotificationCompat.Builder(context, "sms_incoming")
                    .setSmallIcon(android.R.drawable.stat_notify_error)
                    .setContentTitle(if (who != null) "Message from $who not downloaded" else "Message not downloaded")
                    .setContentText("A picture or group message could not be downloaded. Check mobile data and try again.")
                    .setAutoCancel(true)
                    .setContentIntent(open)
                    .addAction(0, "Open", open)
                    .addAction(0, "Try again", retry)
                    .build(),
            )
        } catch (e: SecurityException) {
            // Notifications not allowed.
        }
    }

    fun ensureChannel(manager: NotificationManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            manager.getNotificationChannel("sms_incoming") == null
        ) {
            manager.createNotificationChannel(
                NotificationChannel("sms_incoming", "Text messages", NotificationManager.IMPORTANCE_HIGH),
            )
        }
    }

    /** Tells the carrier the message was fetched, so it is not pushed again. */
    private fun acknowledge(context: Context, transactionId: String, subscription: Int) {
        try {
            val file = File(folder(context), "ack-${System.currentTimeMillis()}.pdu")
            file.writeBytes(MmsPdu.notifyResponse(transactionId))
            val uri = FileProvider.getUriForFile(context, authority(context), file)
            val sent = PendingIntent.getBroadcast(
                context,
                file.name.hashCode(),
                Intent(context, MmsSentReceiver::class.java).putExtra("file", file.absolutePath),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            smsManager(context, subscription).sendMultimediaMessage(context, uri, null, null, sent)
        } catch (e: Exception) {
            Log.w(TAG, "could not acknowledge", e)
        }
    }

    /**
     * Files a retrieved message in the inbox; answers its conversation and
     * the other people in it, or null when it was already filed.
     */
    private fun file(context: Context, m: MmsPdu.Message, location: String, subscription: Int): Pair<Long, List<String>>? {
        val resolver = context.contentResolver
        if (!m.messageId.isNullOrEmpty()) {
            resolver.query(
                Telephony.Mms.CONTENT_URI, arrayOf(Telephony.Mms._ID),
                "${Telephony.Mms.MESSAGE_ID} = ?", arrayOf(m.messageId), null,
            )?.use { if (it.count > 0) return null }
        }
        val own = ownNumbers(context)
        val sender = m.from ?: ""
        val others = (m.to + m.cc).filter { it.isNotBlank() && !isOwn(it, own) }
        // To only this phone: a conversation with the sender. With others
        // (a group), everyone but this phone — which, when Android will not
        // give its number, cannot be told apart unless it is alone in To.
        val people = LinkedHashSet<String>()
        if (sender.isNotEmpty()) people.add(sender)
        if (!(own.isEmpty() && others.size == 1 && m.cc.isEmpty())) people.addAll(others)
        if (people.isEmpty()) people.add("Unknown")
        val threadId = Telephony.Threads.getOrCreateThreadId(context, people)

        val row = resolver.insert(
            Telephony.Mms.Inbox.CONTENT_URI,
            ContentValues().apply {
                put(Telephony.Mms.THREAD_ID, threadId)
                put(Telephony.Mms.DATE, System.currentTimeMillis() / 1000)
                put(Telephony.Mms.DATE_SENT, if (m.date > 0) m.date else System.currentTimeMillis() / 1000)
                put(Telephony.Mms.MESSAGE_BOX, Telephony.Mms.MESSAGE_BOX_INBOX)
                put(Telephony.Mms.READ, 0)
                put(Telephony.Mms.SEEN, 0)
                put(Telephony.Mms.MESSAGE_TYPE, MmsPdu.RETRIEVE_CONF)
                put(Telephony.Mms.MMS_VERSION, MmsPdu.VERSION_1_2 and 0x7F)
                put(Telephony.Mms.CONTENT_TYPE, m.contentType ?: MmsPdu.MULTIPART_RELATED)
                put(Telephony.Mms.CONTENT_LOCATION, location)
                m.messageId?.let { put(Telephony.Mms.MESSAGE_ID, it) }
                m.transactionId?.let { put(Telephony.Mms.TRANSACTION_ID, it) }
                m.subject?.let {
                    put(Telephony.Mms.SUBJECT, it)
                    put(Telephony.Mms.SUBJECT_CHARSET, MmsPdu.UTF8)
                }
                put(Telephony.Mms.MESSAGE_SIZE, m.size)
                if (subscription != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                    put(Telephony.Mms.SUBSCRIPTION_ID, subscription)
                }
            },
        ) ?: return null
        val id = row.lastPathSegment ?: return null

        addAddress(context, id, sender.ifEmpty { "insert-address-token" }, ADDR_FROM)
        for (to in m.to) addAddress(context, id, to, ADDR_TO)
        for (cc in m.cc) addAddress(context, id, cc, ADDR_CC)
        m.parts.forEachIndexed { index, part -> addPart(context, id, part.contentType, part.charset, part.name ?: part.contentLocation ?: "part$index", part.contentId, part.contentLocation, part.data) }
        return Pair(threadId, people.toList())
    }

    private fun addAddress(context: Context, id: String, address: String, type: Int) {
        context.contentResolver.insert(
            Uri.parse("content://mms/$id/addr"),
            ContentValues().apply {
                put(Telephony.Mms.Addr.ADDRESS, address)
                put(Telephony.Mms.Addr.TYPE, type)
                put(Telephony.Mms.Addr.CHARSET, MmsPdu.UTF8)
                put(Telephony.Mms.Addr.MSG_ID, id)
            },
        )
    }

    private fun addPart(
        context: Context,
        id: String,
        contentType: String,
        charset: Int,
        name: String,
        contentId: String?,
        location: String?,
        data: ByteArray,
    ) {
        val text = contentType.equals("text/plain", true) || contentType.equals(MmsPdu.SMIL, true)
        val row = context.contentResolver.insert(
            Uri.parse("content://mms/$id/part"),
            ContentValues().apply {
                put(Telephony.Mms.Part.MSG_ID, id)
                put(Telephony.Mms.Part.CONTENT_TYPE, contentType)
                put(Telephony.Mms.Part.NAME, name)
                put(Telephony.Mms.Part.FILENAME, name)
                put(Telephony.Mms.Part.CONTENT_ID, "<${contentId ?: name.substringBefore('.')}>")
                put(Telephony.Mms.Part.CONTENT_LOCATION, location ?: name)
                if (text) {
                    put(Telephony.Mms.Part.CHARSET, MmsPdu.UTF8)
                    put(Telephony.Mms.Part.TEXT, MmsPdu.decodeText(data, charset))
                }
            },
        ) ?: return
        if (!text) {
            context.contentResolver.openOutputStream(row)?.use { it.write(data) }
        }
    }

    // ---------------------------------------------------------------- sending

    /** A file to send: its path and type. */
    class Attachment(val path: String, val mime: String)

    /**
     * Sends [body] and [attachments] as one MMS to every one of [addresses]
     * (a group when there are several). Throws with a message the user can
     * read when it cannot.
     */
    fun send(context: Context, addresses: List<String>, body: String, attachments: List<Attachment>) {
        // Only as the default SMS app (Google Play's SMS policy, 2026-10-29).
        if (!SmsStore.isDefault(context)) return
        val to = addresses.map { it.trim() }.filter { it.isNotEmpty() }
        require(to.isNotEmpty()) { "Nobody to send it to." }
        val manager = smsManager(context, SubscriptionManager.INVALID_SUBSCRIPTION_ID)
        val limit = try {
            manager.carrierConfigValues.getInt(SmsManager.MMS_CONFIG_MAX_MESSAGE_SIZE, 300 * 1024)
        } catch (e: Exception) {
            300 * 1024
        }.coerceAtLeast(100 * 1024)

        val parts = mutableListOf<MmsPdu.OutPart>()
        val text = body.trim()
        if (text.isNotEmpty()) {
            parts.add(MmsPdu.OutPart("text/plain", "text0.txt", text.toByteArray(Charsets.UTF_8), MmsPdu.UTF8))
        }
        val images = attachments.count { it.mime.startsWith("image/") && !it.mime.contains("gif") }
        // What is left for pictures once the rest is in, shared out between them.
        val fixed = attachments.filter { !(it.mime.startsWith("image/") && !it.mime.contains("gif")) }
            .sumOf { File(it.path).length() } + text.length + 4096
        val perImage = if (images > 0) ((limit - fixed) / images).toInt() else 0
        attachments.forEachIndexed { index, file ->
            val source = File(file.path)
            if (file.mime.startsWith("image/") && !file.mime.contains("gif")) {
                require(perImage > 20 * 1024) { "Too much to send in one message. Send fewer pictures or files." }
                parts.add(MmsPdu.OutPart("image/jpeg", "image$index.jpg", shrink(source, perImage)))
            } else {
                val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(file.mime)
                    ?: source.extension.ifEmpty { "bin" }
                parts.add(MmsPdu.OutPart(file.mime, "file$index.$extension", source.readBytes()))
            }
        }
        require(parts.isNotEmpty()) { "Nothing to send." }

        val transactionId = "T" + java.lang.Long.toHexString(System.currentTimeMillis())
        val pdu = MmsPdu.sendRequest(transactionId, to, null, parts)
        require(pdu.size <= limit) {
            "That is ${pdu.size / 1024} KB, more than your carrier takes in one message (${limit / 1024} KB)."
        }

        // Filed first, as the default app must; moved to sent when it goes.
        val row = if (SmsStore.isDefault(context)) fileOutgoing(context, to, transactionId, parts) else null

        val file = File(folder(context), "out-$transactionId.pdu")
        file.writeBytes(pdu)
        val uri = FileProvider.getUriForFile(context, authority(context), file)
        val sent = PendingIntent.getBroadcast(
            context,
            transactionId.hashCode(),
            Intent(context, MmsSentReceiver::class.java)
                .putExtra("file", file.absolutePath)
                .setData(row)
                // Foreground queue, as a text's (SmsStore.send): no wait behind
                // other apps' broadcasts before "Sending..." becomes sent.
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        manager.sendMultimediaMessage(context, uri, null, null, sent)
        SmsStore.changed(context, mapOf("kind" to "changed"))
    }

    private fun fileOutgoing(context: Context, to: List<String>, transactionId: String, parts: List<MmsPdu.OutPart>): Uri? {
        val threadId = Telephony.Threads.getOrCreateThreadId(context, to.toSet())
        val row = context.contentResolver.insert(
            Telephony.Mms.Outbox.CONTENT_URI,
            ContentValues().apply {
                put(Telephony.Mms.THREAD_ID, threadId)
                put(Telephony.Mms.DATE, System.currentTimeMillis() / 1000)
                put(Telephony.Mms.MESSAGE_BOX, Telephony.Mms.MESSAGE_BOX_OUTBOX)
                put(Telephony.Mms.READ, 1)
                put(Telephony.Mms.SEEN, 1)
                put(Telephony.Mms.MESSAGE_TYPE, MmsPdu.SEND_REQ)
                put(Telephony.Mms.MMS_VERSION, MmsPdu.VERSION_1_2 and 0x7F)
                put(Telephony.Mms.CONTENT_TYPE, MmsPdu.MULTIPART_RELATED)
                put(Telephony.Mms.TRANSACTION_ID, transactionId)
            },
        ) ?: return null
        val id = row.lastPathSegment ?: return row
        addAddress(context, id, "insert-address-token", ADDR_FROM)
        for (address in to) addAddress(context, id, address, ADDR_TO)
        val smil = MmsPdu.smil(parts)
        for (part in listOf(smil) + parts) {
            addPart(context, id, part.contentType, part.charset ?: MmsPdu.UTF8, part.name, part.contentId, part.name, part.data)
        }
        return row
    }

    /** A photo as a JPEG of at most [maxBytes], upright, as large as fits. */
    private fun shrink(source: File, maxBytes: Int): ByteArray {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.path, bounds)
        var sample = 1
        // Nothing an MMS carries needs more than about 1600 pixels a side.
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 1600) sample *= 2
        var bitmap = BitmapFactory.decodeFile(source.path, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: throw IllegalArgumentException("That picture could not be read.")
        val rotation = try {
            when (ExifInterface(source.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        } catch (e: Exception) {
            0f
        }
        if (rotation != 0f) {
            bitmap = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, Matrix().apply { postRotate(rotation) }, true)
        }
        while (true) {
            for (quality in intArrayOf(85, 70, 55, 40)) {
                val out = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
                if (out.size() <= maxBytes) return out.toByteArray()
            }
            if (bitmap.width < 200) break
            bitmap = Bitmap.createScaledBitmap(bitmap, bitmap.width * 3 / 4, bitmap.height * 3 / 4, true)
        }
        throw IllegalArgumentException("That picture is too big to send by MMS.")
    }

    // ---------------------------------------------------------------- reading

    /** One MMS row as first read, before its parts and sender are added. */
    private class Row(
        val id: Long,
        val date: Long,
        val box: Int,
        val read: Boolean,
        val type: Int,
        val subject: String?,
    )

    /**
     * A conversation's MMS messages, in the same shape as SmsStore.messages;
     * with [before] (ms), only those older than it (the next page up).
     *
     * Read in batches (the user asked, 2026-10-23: the SMS app was slow, two
     * more queries for every MMS): the page's rows first, then every part of
     * them in one `mid IN (...)` query on content://mms/part (a fallback of
     * one query per message where a provider refuses it). The sender: for a
     * conversation with one other person, that person, read once; only a
     * group conversation reads each arrived MMS's sender, as Android has no
     * address table to query for many messages at once (content://mms/<id>/addr
     * takes one message id).
     */
    fun messages(context: Context, threadId: Long, limit: Int, before: Long? = null): List<Map<String, Any?>> {
        val rows = mutableListOf<Row>()
        val where = if (before == null) "${Telephony.Mms.THREAD_ID} = ?"
        else "${Telephony.Mms.THREAD_ID} = ? AND ${Telephony.Mms.DATE} < ?"
        // MMS dates are in seconds.
        val args = if (before == null) arrayOf(threadId.toString())
        else arrayOf(threadId.toString(), (before / 1000).toString())
        context.contentResolver.query(
            Telephony.Mms.CONTENT_URI,
            arrayOf(Telephony.Mms._ID, Telephony.Mms.DATE, Telephony.Mms.MESSAGE_BOX, Telephony.Mms.READ, Telephony.Mms.MESSAGE_TYPE, Telephony.Mms.SUBJECT),
            where,
            args,
            "${Telephony.Mms.DATE} DESC",
        )?.use { cursor ->
            while (cursor.moveToNext() && rows.size < limit) {
                rows.add(
                    Row(
                        id = cursor.getLong(0),
                        date = cursor.getLong(1),
                        box = cursor.getInt(2),
                        read = cursor.getInt(3) != 0,
                        type = cursor.getInt(4),
                        subject = cursor.getString(5),
                    ),
                )
            }
        }
        if (rows.isEmpty()) return emptyList()
        val partsOf = partsOf(context, rows.map { it.id })
        val own = ownNumbers(context)
        // One other person: every arrived MMS is from them.
        val only = onlyOtherPerson(context, threadId)?.takeIf { !isOwn(it, own) }
        return rows.map { row ->
            val parts = partsOf[row.id].orEmpty()
            val words = parts.filter { it["contentType"] == "text/plain" }
                .joinToString("\n") { (it["text"] as? String).orEmpty() }
            val sender = if (row.box != Telephony.Mms.MESSAGE_BOX_INBOX) null
            else only ?: sender(context, row.id, own)
            mapOf(
                "id" to -row.id, // Negative: an MMS, never the same as a text's id.
                "mms" to true,
                "address" to (sender ?: ""),
                "senderName" to sender?.let { ContactNames.lookup(context, it) },
                "body" to words.ifEmpty { row.subject ?: "" },
                "date" to row.date * 1000,
                "status" to when {
                    row.type == MmsPdu.NOTIFICATION_IND -> "downloading"
                    row.box == Telephony.Mms.MESSAGE_BOX_INBOX -> "received"
                    row.box == Telephony.Mms.MESSAGE_BOX_SENT -> "sent"
                    row.box == Telephony.Mms.MESSAGE_BOX_OUTBOX -> "sending"
                    row.box == Telephony.Mms.MESSAGE_BOX_FAILED -> "failed"
                    row.box == Telephony.Mms.MESSAGE_BOX_DRAFTS -> "draft"
                    else -> "sent"
                },
                "read" to row.read,
                "parts" to parts.filter {
                    val ct = it["contentType"] as String
                    ct != MmsPdu.SMIL && ct != "text/plain"
                },
            )
        }
    }

    /** Every part of [ids], by message id: one query per 200 ids. */
    private fun partsOf(context: Context, ids: List<Long>): Map<Long, List<Map<String, Any?>>> {
        val byMessage = HashMap<Long, MutableList<Map<String, Any?>>>()
        for (chunk in ids.chunked(200)) {
            try {
                context.contentResolver.query(
                    Uri.parse("content://mms/part"),
                    arrayOf(
                        Telephony.Mms.Part._ID,
                        Telephony.Mms.Part.CONTENT_TYPE,
                        Telephony.Mms.Part.TEXT,
                        Telephony.Mms.Part.NAME,
                        Telephony.Mms.Part.FILENAME,
                        Telephony.Mms.Part.MSG_ID,
                    ),
                    "${Telephony.Mms.Part.MSG_ID} IN (${chunk.joinToString(",") { "?" }})",
                    chunk.map { it.toString() }.toTypedArray(),
                    "${Telephony.Mms.Part._ID} ASC",
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        byMessage.getOrPut(cursor.getLong(5)) { mutableListOf() }.add(partOf(cursor))
                    }
                } ?: throw IllegalStateException("no cursor")
            } catch (e: Exception) {
                // A provider that will not take IN: one message at a time.
                for (id in chunk) byMessage[id] = parts(context, id).toMutableList()
            }
        }
        return byMessage
    }

    private fun partOf(cursor: android.database.Cursor): Map<String, Any?> = mapOf(
        "id" to cursor.getLong(0),
        "contentType" to (cursor.getString(1) ?: "application/octet-stream").lowercase(),
        "text" to cursor.getString(2),
        "name" to (cursor.getString(3) ?: cursor.getString(4)),
    )

    /** The one other person of a conversation, or null for a group (or not known). */
    private fun onlyOtherPerson(context: Context, threadId: Long): String? = try {
        val recipients = context.contentResolver.query(
            Uri.parse("content://mms-sms/conversations?simple=true"),
            arrayOf("recipient_ids"),
            "_id = ?",
            arrayOf(threadId.toString()),
            null,
        )?.use { if (it.moveToFirst()) it.getString(0) else null }
            ?.trim()?.split(' ')?.filter { it.isNotBlank() }
        if (recipients == null || recipients.size != 1) null
        else context.contentResolver.query(
            Uri.parse("content://mms-sms/canonical-address/${recipients[0]}"),
            null,
            null,
            null,
            null,
        )?.use { cursor ->
            val column = cursor.getColumnIndex("address")
            if (cursor.moveToFirst() && column >= 0) cursor.getString(column)?.takeIf { it.isNotBlank() } else null
        }
    } catch (e: Exception) {
        null
    }

    private fun parts(context: Context, messageId: Long): List<Map<String, Any?>> {
        val parts = mutableListOf<Map<String, Any?>>()
        context.contentResolver.query(
            Uri.parse("content://mms/part"),
            arrayOf(Telephony.Mms.Part._ID, Telephony.Mms.Part.CONTENT_TYPE, Telephony.Mms.Part.TEXT, Telephony.Mms.Part.NAME, Telephony.Mms.Part.FILENAME),
            "${Telephony.Mms.Part.MSG_ID} = ?",
            arrayOf(messageId.toString()),
            null,
        )?.use { cursor ->
            while (cursor.moveToNext()) parts.add(partOf(cursor))
        }
        return parts
    }

    /** Who sent an MMS that arrived. */
    private fun sender(context: Context, messageId: Long, own: List<String>): String? =
        context.contentResolver.query(
            Uri.parse("content://mms/$messageId/addr"),
            arrayOf(Telephony.Mms.Addr.ADDRESS),
            "${Telephony.Mms.Addr.TYPE} = ?",
            arrayOf(ADDR_FROM.toString()),
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0)?.takeIf { it != "insert-address-token" && !isOwn(it, own) } else null
        }

    /** A part copied to a file of the app's own, for showing or opening; its path. */
    fun partFile(context: Context, partId: Long, contentType: String?): String? {
        val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(contentType ?: "") ?: "bin"
        val file = File(folder(context), "part-$partId.$extension")
        if (file.exists() && file.length() > 0) return file.absolutePath
        context.contentResolver.openInputStream(Uri.parse("content://mms/part/$partId"))?.use { input ->
            file.outputStream().use { input.copyTo(it) }
        } ?: return null
        return file.absolutePath
    }
}

/** A picture or group message is waiting at the carrier: fetch it. */
class MmsPushReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.WAP_PUSH_DELIVER_ACTION) return
        MmsStore.pushed(context, intent)
    }
}

/** Android's MMS service has downloaded a message (or could not). */
class MmsDownloadedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val ok = resultCode == Activity.RESULT_OK
        val pending = goAsync()
        Thread {
            try {
                MmsStore.downloaded(context, intent, ok)
            } finally {
                pending.finish()
            }
        }.start()
    }
}

/** "Try again" on a message that did not download. */
class MmsRetryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val location = intent.getStringExtra("location") ?: return
        MmsStore.download(
            context,
            location,
            intent.getStringExtra("transactionId") ?: "",
            intent.getIntExtra("subscription", SubscriptionManager.INVALID_SUBSCRIPTION_ID),
            intent.getStringExtra("from"),
        )
    }
}

/** An MMS (or an acknowledgement) went, or failed: files it as sent or failed. */
class MmsSentReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        intent.getStringExtra("file")?.let { File(it).delete() }
        val row = intent.data ?: return
        val ok = resultCode == Activity.RESULT_OK
        try {
            context.contentResolver.update(
                row,
                ContentValues().apply {
                    put(
                        Telephony.Mms.MESSAGE_BOX,
                        if (ok) Telephony.Mms.MESSAGE_BOX_SENT else Telephony.Mms.MESSAGE_BOX_FAILED,
                    )
                },
                null,
                null,
            )
        } catch (e: Exception) {
            // No longer the default app.
        }
        SmsStore.changed(context, mapOf("kind" to "changed"))
    }
}
