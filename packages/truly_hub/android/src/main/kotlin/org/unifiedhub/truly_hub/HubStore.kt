package org.unifiedhub.truly_hub

import android.app.ActivityOptions
import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.net.Uri
import android.provider.ContactsContract
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import org.unifiedhub.truly_notification_access.NotificationHandler
import androidx.core.app.Person
import androidx.core.content.FileProvider
import androidx.core.graphics.drawable.IconCompat
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * The Hub's view of other apps' chats (WhatsApp, Telegram, Signal,
 * Messenger...), built only from the notifications those apps post on this
 * phone: nothing logs in to their servers.
 *
 * [HubNotifications] (Android's notification access, which the user
 * grants in Settings) files each chat notification's messages here, in a
 * database of this app's own on the phone. Nothing is uploaded (see
 * "Privacy rules" in client/CLAUDE.md). A reply typed in the Hub goes back
 * through the notification's own Reply action, so the app sends it
 * itself; that action exists only while the notification is showing.
 */
object HubStore {
    private const val DB = "hub.db"

    /** Conversation key -> the notification's Reply action, while it is up. */
    private val replies = HashMap<String, NotificationCompat.Action>()

    /** Conversation key -> its Mark as read action, while it is up. */
    private val markReads = HashMap<String, NotificationCompat.Action>()

    /**
     * Conversation key -> the keys of its notifications showing now that the
     * Hub filed: what Clear notifications clears (HubClearing, 2026-11-01).
     */
    private val showing = HashMap<String, MutableSet<String>>()

    /** Whether the notification [sbnKey] was filed and is still showing. */
    @Synchronized
    fun isFiled(sbnKey: String) = showing.values.any { sbnKey in it }

    @Synchronized
    private fun shown(chat: String, sbnKey: String) {
        showing.getOrPut(chat) { mutableSetOf() }.add(sbnKey)
    }

    /** Conversation key -> what a tap on the notification opens. */
    private val opens = HashMap<String, PendingIntent>()

    private val listeners = mutableSetOf<(Map<String, Any?>) -> Unit>()
    private val main = Handler(Looper.getMainLooper())

    fun listen(listener: (Map<String, Any?>) -> Unit) {
        listeners.add(listener)
    }

    fun unlisten(listener: (Map<String, Any?>) -> Unit) {
        listeners.remove(listener)
    }

    private fun changed(event: Map<String, Any?>) {
        main.post { for (l in listeners.toList()) l(event) }
    }

    private class Helper(context: Context) : SQLiteOpenHelper(context, DB, null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE conversations (key TEXT PRIMARY KEY, package TEXT NOT NULL, " +
                    "app TEXT NOT NULL, title TEXT NOT NULL, grp INTEGER NOT NULL DEFAULT 0, " +
                    "lastAt INTEGER NOT NULL, snippet TEXT, unread INTEGER NOT NULL DEFAULT 0)",
            )
            db.execSQL(
                "CREATE TABLE messages (id INTEGER PRIMARY KEY AUTOINCREMENT, key TEXT NOT NULL, " +
                    "sender TEXT, text TEXT NOT NULL, at INTEGER NOT NULL, mine INTEGER NOT NULL, " +
                    "UNIQUE (key, sender, text, at))",
            )
            db.execSQL("CREATE INDEX messages_key ON messages (key, at)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}
    }

    @Volatile private var helper: Helper? = null

    private fun db(context: Context): SQLiteDatabase =
        (helper ?: synchronized(this) { helper ?: Helper(context.applicationContext).also { helper = it } })
            .writableDatabase

    private fun appName(context: Context, pkg: String): String = try {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    } catch (e: PackageManager.NameNotFoundException) {
        pkg
    }

    // ------------------------------------------------------------ arriving

    /** One of our own apps: All In One or any sub-app ("<it>.<sub-app>"). */
    fun isOurs(pkg: String): Boolean =
        pkg == BASE_PACKAGE || pkg.startsWith("$BASE_PACKAGE.")

    private const val BASE_PACKAGE = "org.unifiedhub.android"

    /** A notification went up: file it when it is a chat's. */
    @Synchronized
    fun posted(context: Context, sbn: StatusBarNotification) {
        // Never our own apps' (All In One and every sub-app, such as Truly
        // Suite Phone and SMS): their texts and chats are in the Hub already,
        // as Truly chats or the phone's SMS, and filing their notifications
        // too showed each one twice (the user asked, 2026-10-14).
        if (isOurs(sbn.packageName)) return
        val n = sbn.notification ?: return
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)
        val isChat = style != null || n.category == Notification.CATEGORY_MESSAGE
        if (!isChat) {
            // Calls, email and social apps, one line each (the user asked,
            // 2026-10-28: "how can we get more notifications in the hub").
            lineOf(context, sbn, n)?.let { fileLine(context, sbn, n, it) }
            return
        }

        val extras = n.extras
        val title = (style?.conversationTitle ?: extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)
            ?: extras.getCharSequence(Notification.EXTRA_TITLE))?.toString()?.trim().orEmpty()
        if (title.isEmpty()) return
        val shortcut = n.shortcutId
        val key = "${sbn.packageName}|${shortcut ?: title}"
        val group = style?.isGroupConversation ?: false

        // Each message it shows: its sender (null for this phone's user) and when.
        val messages = mutableListOf<Triple<String?, String, Long>>()
        if (style != null) {
            for (m in style.messages) {
                val text = m.text?.toString()?.trim().orEmpty()
                if (text.isEmpty()) continue
                val person: Person? = m.person
                val mine = person == null || person.key == style.user.key && person.name == style.user.name
                messages.add(Triple(if (mine) null else person?.name?.toString(), text, m.timestamp))
            }
        } else {
            val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
            if (text.isNotEmpty()) messages.add(Triple(title, text, sbn.postTime))
        }
        if (messages.isEmpty()) return
        shown(key, sbn.key)

        // What can be done with it while it is showing.
        val actions = (0 until NotificationCompat.getActionCount(n)).mapNotNull { NotificationCompat.getAction(n, it) }
        actions.firstOrNull { a ->
            a.semanticAction == NotificationCompat.Action.SEMANTIC_ACTION_REPLY ||
                a.remoteInputs?.any { it.allowFreeFormInput } == true
        }?.let { replies[key] = it }
        actions.firstOrNull { it.semanticAction == NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ }
            ?.let { markReads[key] = it }
        n.contentIntent?.let { opens[key] = it }

        val db = db(context)
        var added = 0
        db.beginTransaction()
        try {
            for ((sender, text, at) in messages) {
                val row = db.insertWithOnConflict(
                    "messages",
                    null,
                    ContentValues().apply {
                        put("key", key)
                        put("sender", sender)
                        put("text", text)
                        put("at", at)
                        put("mine", if (sender == null) 1 else 0)
                    },
                    SQLiteDatabase.CONFLICT_IGNORE,
                )
                if (row != -1L && sender != null) added++
            }
            val last = messages.maxBy { it.third }
            val existing = db.rawQuery("SELECT unread FROM conversations WHERE key = ?", arrayOf(key)).use {
                if (it.moveToFirst()) it.getInt(0) else null
            }
            db.insertWithOnConflict(
                "conversations",
                null,
                ContentValues().apply {
                    put("key", key)
                    put("package", sbn.packageName)
                    put("app", appName(context, sbn.packageName))
                    put("title", title)
                    put("grp", if (group) 1 else 0)
                    put("lastAt", last.third)
                    put("snippet", (if (group && last.first != null) "${last.first}: " else "") + last.second)
                    put("unread", (existing ?: 0) + added)
                },
                SQLiteDatabase.CONFLICT_REPLACE,
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        if (added > 0 || messages.any { it.first == null }) {
            changed(mapOf("kind" to "message", "key" to key))
        }

        // The chat's picture, only as this app's own notification carries it
        // (the user asked, 2026-10-15): never a phone contact's photo. In a
        // one-to-one chat, the other person's Person icon, newest first, then
        // the notification's large icon; in a group the large icon only, since
        // a Person icon there is one member's, not the group's.
        val personIcon: IconCompat? = if (style == null || group) null else style.messages.asReversed()
            .mapNotNull { it.person }
            .firstOrNull { p -> !(p.key == style.user.key && p.name == style.user.name) && p.icon != null }
            ?.icon
        val largeIcon = largeIconOf(n)
        if (personIcon != null || largeIcon != null) {
            val app = context.applicationContext
            val pkg = sbn.packageName
            avatarWork.execute {
                try {
                    saveAvatar(app, key, pkg, personIcon, largeIcon)
                } catch (e: Exception) {
                    // A picture that will not load leaves the logo showing.
                }
            }
        }
    }

    // ------------------------------------------------- calls, email, social

    /** A notification that is not a chat's, filed as one line from [who]. */
    private data class Line(val key: String, val who: String, val text: String, val at: Long)

    /** CATEGORY_MISSED_CALL (Android 11), spelt out for older SDKs. */
    private const val CATEGORY_MISSED_CALL = "missed_call"

    /** Notification.EXTRA_CALL_TYPE / EXTRA_CALL_PERSON (Android 12, CallStyle). */
    private const val EXTRA_CALL_TYPE = "android.callType"
    private const val EXTRA_CALL_PERSON = "android.callPerson"
    private const val CALL_TYPE_INCOMING = 1
    private const val CALL_TYPE_SCREENING = 3

    /**
     * Apps whose messages and mentions often come as plain notifications
     * rather than chats (the user asked, 2026-10-28: Instagram, TikTok, X
     * and the like). Their chat-style ones go the usual way.
     */
    private val socialApps = setOf(
        "com.instagram.android", "com.instagram.barcelona", "com.zhiliaoapp.musically",
        "com.ss.android.ugc.trill", "com.twitter.android", "com.snapchat.android",
        "com.facebook.katana", "com.facebook.lite", "com.reddit.frontpage", "com.discord",
        "com.linkedin.android", "com.pinterest", "tv.twitch.android.app", "com.tumblr",
        "org.joinmastodon.android", "xyz.blueskyweb.app", "com.bereal.ft",
    )

    /**
     * What a call's, an email's or a social app's notification says, as a
     * line in its person's conversation; null for anything else (kept
     * nowhere). Calls: the missed call, and the call while it rings (never
     * the call going on once answered). No voicemail (the user said no,
     * 2026-10-28).
     */
    private fun lineOf(context: Context, sbn: StatusBarNotification, n: Notification): Line? {
        val extras = n.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = (extras.getCharSequence(Notification.EXTRA_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_BIG_TEXT))?.toString()?.trim().orEmpty()
        val pkg = sbn.packageName
        // The phone app's "when" stays the call's for every update of it.
        val callAt = if (n.`when` > 0) n.`when` else sbn.postTime
        when (n.category) {
            CATEGORY_MISSED_CALL -> {
                val who = callerOf(extras, title, text) ?: return null
                return Line("$pkg|$who", who, "Missed call", callAt)
            }
            Notification.CATEGORY_CALL -> {
                // Ringing only: CallStyle says so on Android 12 and up; before
                // it, a ringing call is the one with a full-screen screen.
                val type = extras.getInt(EXTRA_CALL_TYPE, 0)
                val ringing = if (type != 0) {
                    type == CALL_TYPE_INCOMING || type == CALL_TYPE_SCREENING
                } else {
                    n.fullScreenIntent != null
                }
                if (!ringing) return null
                val who = callerOf(extras, title, text) ?: return null
                return Line("$pkg|$who", who, "Incoming call", callAt)
            }
            Notification.CATEGORY_EMAIL -> {
                if (title.isEmpty()) return null
                val subject = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
                // The expanded notification's first lines of the email
                // (the user asked, 2026-12-15: "add the preview"): the big
                // text, which most mail apps start with the subject again.
                val big = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
                val preview = when {
                    big.isEmpty() || big == subject -> ""
                    subject.isNotEmpty() && big.startsWith(subject) -> big.substring(subject.length).trim()
                    else -> big
                }
                // Gmail has a channel of its own (2026-12-15), so its
                // lines are the subject alone, no "Email: " before it.
                val head = when {
                    subject.isEmpty() -> "Email"
                    pkg == "com.google.android.gm" -> subject
                    else -> "Email: $subject"
                }
                val said = if (preview.isEmpty()) head else "$head\n$preview"
                return Line("$pkg|$title", title, said, sbn.postTime)
            }
        }
        val social = n.category == Notification.CATEGORY_SOCIAL || pkg in socialApps
        if (!social || title.isEmpty() || text.isEmpty()) return null
        // An app's own name as the title ("Instagram") is no person: its
        // lines go together under the app.
        return Line("$pkg|$title", title, text, sbn.postTime)
    }

    /**
     * Who a call notification is about: CallStyle's caller when it names
     * one, else the title, unless the title only says what happened
     * ("Missed call", "Incoming call", "2 missed calls"), when the text
     * names them.
     */
    private fun callerOf(extras: Bundle, title: String, text: String): String? {
        val person = when {
            Build.VERSION.SDK_INT >= 33 ->
                extras.getParcelable(EXTRA_CALL_PERSON, android.app.Person::class.java)
            Build.VERSION.SDK_INT >= 31 ->
                @Suppress("DEPRECATION") extras.getParcelable<android.app.Person>(EXTRA_CALL_PERSON)
            else -> null
        }?.name?.toString()?.trim()
        if (!person.isNullOrEmpty()) return person
        val saysOnly = title.contains("call", ignoreCase = true) &&
            (title.contains("missed", ignoreCase = true) || title.contains("incoming", ignoreCase = true))
        val who = if (saysOnly || title.isEmpty()) text.lineSequence().firstOrNull()?.trim() else title
        return who?.takeIf { it.isNotEmpty() }
    }

    /** Files [line] as its conversation's newest, unseen, line. */
    private fun fileLine(context: Context, sbn: StatusBarNotification, n: Notification, line: Line) {
        n.contentIntent?.let { opens[line.key] = it }
        shown(line.key, sbn.key)
        val db = db(context)
        var added = false
        db.beginTransaction()
        try {
            added = db.insertWithOnConflict(
                "messages",
                null,
                ContentValues().apply {
                    put("key", line.key)
                    put("sender", line.who)
                    put("text", line.text)
                    put("at", line.at)
                    put("mine", 0)
                },
                SQLiteDatabase.CONFLICT_IGNORE,
            ) != -1L
            if (added) {
                val existing = db.rawQuery("SELECT unread FROM conversations WHERE key = ?", arrayOf(line.key)).use {
                    if (it.moveToFirst()) it.getInt(0) else null
                }
                db.insertWithOnConflict(
                    "conversations",
                    null,
                    ContentValues().apply {
                        put("key", line.key)
                        put("package", sbn.packageName)
                        put("app", appName(context, sbn.packageName))
                        put("title", line.who)
                        put("grp", 0)
                        put("lastAt", line.at)
                        put("snippet", line.text)
                        put("unread", (existing ?: 0) + 1)
                    },
                    SQLiteDatabase.CONFLICT_REPLACE,
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        if (added) changed(mapOf("kind" to "message", "key" to line.key))
        // The caller's or sender's picture, as a chat's.
        val largeIcon = largeIconOf(n) ?: return
        val app = context.applicationContext
        val pkg = sbn.packageName
        avatarWork.execute {
            try {
                saveAvatar(app, line.key, pkg, null, largeIcon)
            } catch (e: Exception) {
                // A picture that will not load leaves the logo showing.
            }
        }
    }

    // ------------------------------------------------------------ pictures

    /** Pictures are drawn and saved one at a time, off the listener's thread. */
    private val avatarWork = Executors.newSingleThreadExecutor()

    /** At most this many pixels across: a row shows them 40 dp round. */
    private const val AVATAR_PX = 128

    private const val AVATAR_DIR = "hub_avatars"

    private fun avatarDir(context: Context) = File(context.filesDir, AVATAR_DIR)

    /** A conversation key's file name prefix: its SHA-1, as keys hold any text. */
    private fun keyHash(key: String) = sha1(key.toByteArray())

    private fun sha1(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it) }

    /** The notification's large icon, whichever way the app gave it. */
    private fun largeIconOf(n: Notification): Icon? {
        n.getLargeIcon()?.let { return it }
        @Suppress("DEPRECATION")
        val raw = n.extras.get(Notification.EXTRA_LARGE_ICON)
        return when (raw) {
            is Icon -> raw
            is Bitmap -> Icon.createWithBitmap(raw)
            else -> null
        }
    }

    /** [d] drawn at most [AVATAR_PX] across, keeping its shape. */
    private fun bitmapOf(d: Drawable?): Bitmap? {
        if (d == null) return null
        val w = d.intrinsicWidth.takeIf { it > 0 } ?: AVATAR_PX
        val h = d.intrinsicHeight.takeIf { it > 0 } ?: AVATAR_PX
        val scale = minOf(1f, AVATAR_PX.toFloat() / maxOf(w, h))
        val bw = maxOf(1, (w * scale).roundToInt())
        val bh = maxOf(1, (h * scale).roundToInt())
        if (d is BitmapDrawable && d.bitmap != null) return Bitmap.createScaledBitmap(d.bitmap, bw, bh, true)
        val bitmap = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        d.setBounds(0, 0, bw, bh)
        d.draw(Canvas(bitmap))
        return bitmap
    }

    private fun pngOf(bitmap: Bitmap): ByteArray =
        ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()

    /**
     * A rough 64-bit fingerprint (8x8, lighter or darker than the mean, on
     * white), for telling an app's launcher icon from a picture although
     * the two were drawn at different sizes.
     */
    private fun fingerprint(bitmap: Bitmap): Long {
        val small = Bitmap.createScaledBitmap(bitmap, 8, 8, true)
        val grey = IntArray(64) { i ->
            val c = small.getPixel(i % 8, i / 8)
            val a = Color.alpha(c)
            fun on(v: Int) = (v * a + 255 * (255 - a)) / 255
            (on(Color.red(c)) * 30 + on(Color.green(c)) * 59 + on(Color.blue(c)) * 11) / 100
        }
        val mean = grey.average()
        var bits = 0L
        for (i in 0 until 64) if (grey[i] > mean) bits = bits or (1L shl i)
        return bits
    }

    /** Each app's launcher icon's fingerprint, worked out once per run. */
    private val launcherPrints = HashMap<String, Long?>()

    private fun launcherPrint(context: Context, pkg: String): Long? = synchronized(launcherPrints) {
        if (launcherPrints.containsKey(pkg)) return launcherPrints[pkg]
        val print = try {
            bitmapOf(context.packageManager.getApplicationIcon(pkg))?.let { fingerprint(it) }
        } catch (e: Exception) {
            null
        }
        launcherPrints[pkg] = print
        print
    }

    /** Pictures found to be an app's generic one, never shown again. */
    private fun genericPrefs(context: Context) = context.getSharedPreferences(AVATAR_DIR, Context.MODE_PRIVATE)

    /**
     * Whether [png] (hash [hash]) is this conversation's own picture rather
     * than the app's generic one: not the app's launcher icon (nearly the
     * same fingerprint), and not the very picture another of its chats, of
     * another name, already has (an app's default silhouette or logo is the
     * same for every chat; a person's picture is theirs alone). Such a
     * picture is remembered as generic and taken off the others too.
     */
    private fun isOwn(context: Context, key: String, pkg: String, bitmap: Bitmap, hash: String): Boolean {
        val prefs = genericPrefs(context)
        if (prefs.getStringSet("generic", emptySet())!!.contains(hash)) return false
        launcherPrint(context, pkg)?.let { app ->
            if (java.lang.Long.bitCount(app xor fingerprint(bitmap)) <= 6) return false
        }
        val mine = keyHash(key)
        val same = avatarDir(context).listFiles()?.filter {
            it.name.endsWith("-$hash.png") && !it.name.startsWith("$mine-")
        }.orEmpty()
        if (same.isEmpty()) return true
        // The same person filed under two keys (renamed, say) keeps it: only
        // a chat of another name makes it generic.
        val titles = HashMap<String, String>()
        db(context).rawQuery("SELECT key, title FROM conversations WHERE package = ?", arrayOf(pkg)).use {
            while (it.moveToNext()) titles[keyHash(it.getString(0))] = it.getString(1).trim().lowercase()
        }
        val title = titles[mine]
        // A file of a chat no longer filed (or another app's) proves nothing.
        val others = same.filter { f -> titles[f.name.substringBefore('-')]?.let { it != title } ?: false }
        if (others.isEmpty()) return true
        prefs.edit().putStringSet("generic", prefs.getStringSet("generic", emptySet())!! + hash).apply()
        for (f in others) {
            f.delete()
        }
        changed(mapOf("kind" to "avatar"))
        return false
    }

    /**
     * Saves the conversation's picture as hub_avatars/<key hash>-<picture
     * hash>.png, in this app's own files (never uploaded). The picture's
     * hash in the name makes a new picture a new path, so the Hub's rows
     * never show a cached old one; the very same picture is not written
     * again.
     */
    private fun saveAvatar(context: Context, key: String, pkg: String, person: IconCompat?, large: Icon?) {
        val candidates = listOf<() -> Drawable?>(
            { person?.loadDrawable(context) },
            { large?.loadDrawable(context) },
        )
        for (load in candidates) {
            val bitmap = try {
                bitmapOf(load())
            } catch (e: Exception) {
                null // An icon of a resource or file this app cannot read.
            } ?: continue
            val png = pngOf(bitmap)
            val hash = sha1(png).take(16)
            val dir = avatarDir(context).apply { mkdirs() }
            val prefix = "${keyHash(key)}-"
            val file = File(dir, "$prefix$hash.png")
            // The picture it already has: nothing to do (a chat's
            // notification is posted again with every message).
            if (file.exists()) return
            if (!isOwn(context, key, pkg, bitmap, hash)) continue
            val part = File(dir, "$prefix$hash.part")
            part.writeBytes(png)
            if (!part.renameTo(file)) {
                part.delete()
                return
            }
            dir.listFiles()?.filter { it.name.startsWith(prefix) && it.name != file.name }?.forEach { it.delete() }
            changed(mapOf("kind" to "avatar", "key" to key))
            return
        }
    }

    /** Conversation key hash -> its picture's path, from one look at the folder. */
    private fun avatarPaths(context: Context): Map<String, String> {
        val paths = HashMap<String, String>()
        for (f in avatarDir(context).listFiles().orEmpty()) {
            if (f.name.endsWith(".png")) paths[f.name.substringBefore('-')] = f.absolutePath
        }
        return paths
    }

    /** Takes a forgotten conversation's picture away with it. */
    private fun deleteAvatar(context: Context, key: String) {
        val prefix = "${keyHash(key)}-"
        avatarDir(context).listFiles()?.filter { it.name.startsWith(prefix) }?.forEach { it.delete() }
    }

    /**
     * The notification went: its actions go with it. Taken away because it
     * was read in the app itself (or swiped), it counts as read here too,
     * which is what keeps the two in step.
     */
    @Synchronized
    fun removed(context: Context, sbn: StatusBarNotification, reason: Int) {
        synchronized(this) {
            showing.values.forEach { it.remove(sbn.key) }
            showing.values.removeAll { it.isEmpty() }
        }
        val n = sbn.notification ?: return
        val title = (n.extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)
            ?: n.extras.getCharSequence(Notification.EXTRA_TITLE))?.toString()?.trim().orEmpty()
        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)
        val chat = style != null || n.category == Notification.CATEGORY_MESSAGE
        // A call's, an email's or a social app's line is under its person.
        val key = if (chat) {
            "${sbn.packageName}|${n.shortcutId ?: style?.conversationTitle?.toString()?.trim() ?: title}"
        } else {
            lineOf(context, sbn, n)?.key ?: return
        }
        replies.remove(key)
        markReads.remove(key)
        // Also when the app takes them all away, or their group goes: what
        // apps often do once the chat is read in them (2026-10-20: the
        // Hub's count stayed).
        if (reason == NotificationListenerService.REASON_APP_CANCEL ||
            reason == NotificationListenerService.REASON_APP_CANCEL_ALL ||
            reason == NotificationListenerService.REASON_GROUP_SUMMARY_CANCELED ||
            reason == NotificationListenerService.REASON_CANCEL ||
            reason == NotificationListenerService.REASON_CLICK
        ) {
            db(context).update("conversations", ContentValues().apply { put("unread", 0) }, "key = ?", arrayOf(key))
            changed(mapOf("kind" to "read", "key" to key))
        }
    }

    // ------------------------------------------------------------- reading

    fun conversations(context: Context): List<Map<String, Any?>> {
        val avatars = avatarPaths(context)
        val list = db(context).rawQuery(
            "SELECT key, package, app, title, grp, lastAt, snippet, unread FROM conversations ORDER BY lastAt DESC",
            null,
        ).use { c ->
            val list = mutableListOf<Map<String, Any?>>()
            while (c.moveToNext()) {
                val key = c.getString(0)
                list.add(
                    mapOf(
                        "key" to key,
                        "package" to c.getString(1),
                        "app" to c.getString(2),
                        "title" to c.getString(3),
                        "group" to (c.getInt(4) != 0),
                        "lastAt" to c.getLong(5),
                        "snippet" to c.getString(6),
                        "unread" to c.getInt(7),
                        "canReply" to replies.containsKey(key),
                        // Its picture from its own app's notifications, or null.
                        "avatar" to avatars[keyHash(key)],
                    ),
                )
            }
            list
        }
        // A picture left behind by a conversation forgotten while it was
        // being saved goes now.
        if (avatars.isNotEmpty()) {
            val kept = list.map { keyHash(it["key"] as String) }.toSet()
            for ((hash, path) in avatars) if (hash !in kept) File(path).delete()
        }
        return list
    }

    /**
     * How many messages the Hub kept with each person, by name, for the
     * UnifiedHubFrequency (FrequencyChannel): a one-to-one chat counts every
     * message in it, both ways, for its title; a group counts each member's
     * own messages for their name, since that is how the Hub shows them.
     */
    fun countsByName(context: Context): Map<String, Long> {
        val counts = HashMap<String, Long>()
        fun add(name: String?, n: Long) {
            val who = name?.trim().orEmpty()
            if (who.isNotEmpty() && n > 0) counts[who] = (counts[who] ?: 0) + n
        }
        val db = db(context)
        db.rawQuery(
            "SELECT c.title, COUNT(m.id) FROM conversations AS c JOIN messages AS m ON m.key = c.key " +
                "WHERE c.grp = 0 GROUP BY c.key",
            null,
        ).use { while (it.moveToNext()) add(it.getString(0), it.getLong(1)) }
        db.rawQuery(
            "SELECT m.sender, COUNT(*) FROM messages AS m JOIN conversations AS c ON c.key = m.key " +
                "WHERE c.grp = 1 AND m.sender IS NOT NULL GROUP BY m.sender",
            null,
        ).use { while (it.moveToNext()) add(it.getString(0), it.getLong(1)) }
        return counts
    }

    /**
     * The chats with [text] in any message they kept (the Hub's search,
     * "Contents"), newest first. SQLite's LIKE ignores case for A to Z.
     */
    fun search(context: Context, text: String, limit: Int = 500): List<String> {
        val q = text.trim()
        if (q.isEmpty()) return emptyList()
        val like = "%" + q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
        return db(context).rawQuery(
            "SELECT c.key FROM conversations AS c WHERE c.snippet LIKE ? ESCAPE '\\' " +
                "OR EXISTS (SELECT 1 FROM messages AS m WHERE m.key = c.key AND m.text LIKE ? ESCAPE '\\') " +
                "ORDER BY c.lastAt DESC LIMIT ?",
            arrayOf(like, like, limit.toString()),
        ).use { c ->
            val keys = mutableListOf<String>()
            while (c.moveToNext()) keys.add(c.getString(0))
            keys
        }
    }

    fun messages(context: Context, key: String, limit: Int = 500): List<Map<String, Any?>> =
        db(context).rawQuery(
            "SELECT id, sender, text, at, mine FROM messages WHERE key = ? ORDER BY at DESC, id DESC LIMIT ?",
            arrayOf(key, limit.toString()),
        ).use { c ->
            val list = mutableListOf<Map<String, Any?>>()
            while (c.moveToNext()) {
                list.add(
                    mapOf(
                        "id" to c.getLong(0),
                        "sender" to c.getString(1),
                        "text" to c.getString(2),
                        "at" to c.getLong(3),
                        "mine" to (c.getInt(4) != 0),
                    ),
                )
            }
            list.reverse()
            list
        }

    fun canReply(key: String) = replies.containsKey(key)

    // ------------------------------------------------------------ acting

    /**
     * Sends [text] through the chat's own app, by its notification's Reply
     * action. "ok", or "noReply" when the notification (and so the action)
     * is gone, or "failed".
     */
    @Synchronized
    fun reply(context: Context, key: String, text: String): String {
        val action = replies[key] ?: return "noReply"
        val inputs = action.remoteInputs ?: return "noReply"
        return try {
            val intent = Intent()
            val results = Bundle()
            for (input in inputs) results.putCharSequence(input.resultKey, text)
            val platform = inputs.map { input ->
                RemoteInput.Builder(input.resultKey).setLabel(input.label)
                    .setAllowFreeFormInput(input.allowFreeFormInput).build()
            }.toTypedArray()
            RemoteInput.addResultsToIntent(platform, intent, results)
            action.actionIntent?.send(context, 0, intent) ?: return "noReply"
            // Filed now; the app's updated notification confirms it (and
            // the same message is not filed twice, being the same text and
            // sender a moment later only if the app keeps our time).
            db(context).insert(
                "messages",
                null,
                ContentValues().apply {
                    put("key", key)
                    putNull("sender")
                    put("text", text)
                    put("at", System.currentTimeMillis())
                    put("mine", 1)
                },
            )
            db(context).update(
                "conversations",
                ContentValues().apply {
                    put("lastAt", System.currentTimeMillis())
                    put("snippet", text)
                    put("unread", 0)
                },
                "key = ?",
                arrayOf(key),
            )
            changed(mapOf("kind" to "message", "key" to key))
            "ok"
        } catch (e: PendingIntent.CanceledException) {
            replies.remove(key)
            "noReply"
        } catch (e: Exception) {
            "failed"
        }
    }

    /** Read in the Hub: read in the app too, where it offers Mark as read. */
    @Synchronized
    fun markRead(context: Context, key: String) {
        db(context).update("conversations", ContentValues().apply { put("unread", 0) }, "key = ?", arrayOf(key))
        try {
            markReads.remove(key)?.actionIntent?.send()
        } catch (e: Exception) {
            // Gone already: nothing to tell the app.
        }
        // Clear notifications, "when read" for its app (2026-11-01).
        if (HubClearing.modeOf(context, key.substringBefore('|')) == HubClearing.READ) {
            showing[key]?.toList()?.let {
                org.unifiedhub.truly_notification_access.TrulyNotificationListener.cancel(it)
            }
        }
    }

    /**
     * Opens the chat in its own app, as close to the conversation as that
     * app allows: our own texting apps straight on the conversation with
     * that number ([openTexts]); the notification's own tap while this run
     * still has it ("chat"); else a link the app understands, to the
     * contact's number from the address book (or the title, when it is a
     * number), with [text] written in where the app takes it ("chat" /
     * "chatText"); else just the app ("app"). "failed" when the app is not
     * there.
     */
    fun open(context: Context, key: String, text: String?): String {
        val pkg = key.substringBefore('|')
        val title = titleOf(context, key)
        val number = title?.let { numberIn(it) ?: numberFor(context, it) }
        if (number != null && pkg in OUR_TEXTING_APPS) {
            openTexts(context, pkg, number, text)?.let { return it }
        }
        try {
            opens[key]?.let {
                // Android 14 on: another app's tap opens its screen from
                // here only when this app, in front, lets it (2026-10-21:
                // without it, Go To Conversation in Messenger did nothing).
                val options = if (Build.VERSION.SDK_INT >= 34) {
                    ActivityOptions.makeBasic()
                        .setPendingIntentBackgroundActivityStartMode(
                            ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED,
                        )
                        .toBundle()
                } else {
                    null
                }
                it.send(context, 0, null, null, null, null, options)
                return "chat"
            }
        } catch (e: Exception) {
            opens.remove(key)
        }
        if (number != null && pkg == defaultSmsApp(context)) {
            // The phone's texting app, whichever it is: its conversation
            // with them, the words written in (2026-10-27).
            try {
                val words = text?.trim().orEmpty()
                context.startActivity(
                    Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(number)))
                        .setPackage(pkg)
                        .apply { if (words.isNotEmpty()) putExtra("sms_body", words) }
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                return if (words.isNotEmpty()) "chatText" else "chat"
            } catch (e: Exception) {
                // It took no such link: the app itself, below.
            }
        }
        if (number != null) {
            chatLink(pkg, number, text)?.let { (uri, carriesText) ->
                try {
                    context.startActivity(
                        Intent(Intent.ACTION_VIEW, uri).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                    return if (carriesText) "chatText" else "chat"
                } catch (e: Exception) {
                    // That app took no such link after all: the app itself.
                }
            }
        }
        val launch = context.packageManager.getLaunchIntentForPackage(pkg) ?: return "failed"
        context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return "app"
    }

    /** The link that opens [pkg] on a chat with [number]; whether it carries the text. */
    internal fun chatLink(pkg: String, number: String, text: String?): Pair<Uri, Boolean>? {
        val digits = number.filter { it.isDigit() }
        if (digits.length < 6) return null
        val words = text?.trim().orEmpty()
        val encoded = Uri.encode(words)
        return when (pkg) {
            "com.whatsapp", "com.whatsapp.w4b" -> Pair(
                Uri.parse("https://api.whatsapp.com/send?phone=$digits" + if (words.isEmpty()) "" else "&text=$encoded"),
                words.isNotEmpty(),
            )
            "org.thoughtcrime.securesms" -> Pair(Uri.parse("https://signal.me/#p/+$digits"), false)
            "org.telegram.messenger", "org.telegram.messenger.web" -> Pair(
                Uri.parse("tg://resolve?phone=$digits" + if (words.isEmpty()) "" else "&text=$encoded"),
                words.isNotEmpty(),
            )
            "com.viber.voip" -> Pair(Uri.parse("viber://chat?number=%2B$digits"), false)
            else -> null
        }
    }

    /** Our apps with truly_sms, opened on a conversation by [openTexts]. */
    private val OUR_TEXTING_APPS = setOf("com.trulysuite.sms", "com.trulysuite.spamblocker")

    /**
     * Our own texting app [pkg] (Truly Suite SMS App, Spam Blocker) opened
     * on the conversation with [number], [text] written in (the user asked,
     * 2026-10-27: Go To Conversation in Truly Suite Spam Blocker did not
     * open Barry Lange's). Its own screen, as its new-text notification
     * opens it ("smsAddress", read by truly_telephony's PhoneChannel), so it
     * works while its "text with" door is switched off too. Null when it
     * would not open.
     */
    private fun openTexts(context: Context, pkg: String, number: String, text: String?): String? {
        val launch = context.packageManager.getLaunchIntentForPackage(pkg) ?: return null
        val words = text?.trim().orEmpty()
        return try {
            context.startActivity(
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra("smsAddress", number)
                    .apply { if (words.isNotEmpty()) putExtra("sms_body", words) },
            )
            if (words.isNotEmpty()) "chatText" else "chat"
        } catch (e: Exception) {
            null
        }
    }

    /** The phone's default SMS app, or null. */
    private fun defaultSmsApp(context: Context): String? = try {
        android.provider.Telephony.Sms.getDefaultSmsPackage(context)
    } catch (e: Exception) {
        null
    }

    /** [title] itself when it is a phone number (a stranger's chat), else null. */
    private fun numberIn(title: String): String? {
        val t = title.trim()
        if (!t.matches(Regex("[-+0-9 ().]+"))) return null
        return if (t.count { it.isDigit() } >= 6) t else null
    }

    /** The chat's title as filed (the person or group's name). */
    private fun titleOf(context: Context, key: String): String? =
        db(context).rawQuery("SELECT title, grp FROM conversations WHERE key = ?", arrayOf(key)).use {
            // A group has no one number to open it by.
            if (it.moveToFirst() && it.getInt(1) == 0) it.getString(0) else null
        }

    /** The number of the contact whose name is exactly [name], or null. */
    fun numberFor(context: Context, name: String): String? = try {
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} = ?",
            arrayOf(name),
            "${ContactsContract.CommonDataKinds.Phone.IS_SUPER_PRIMARY} DESC",
        )?.use { if (it.moveToFirst()) it.getString(0) else null }
    } catch (e: Exception) {
        null // Contacts not allowed.
    }

    /**
     * Hands [paths] (pictures, videos, files) to the chat's app through
     * Android's share, for the user to send there: no app lets another put a
     * file into one of its chats. WhatsApp is pointed at the contact when
     * their number is known ("jid"); the others show their own "send to"
     * list. False when the app would not take them.
     */
    fun share(context: Context, key: String, paths: List<String>, mimes: List<String>, text: String?): Boolean {
        val pkg = key.substringBefore('|')
        if (paths.isEmpty()) {
            // Words alone (a link, a note shared to All In One).
            if (text.isNullOrBlank()) return false
            val intent = Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, text)
                .setPackage(pkg)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return try {
                context.startActivity(intent)
                true
            } catch (e: Exception) {
                false
            }
        }
        val authority = "${context.packageName}.mmsfiles"
        val folder = File(context.cacheDir, "share").apply { mkdirs() }
        val uris = ArrayList<Uri>()
        paths.forEachIndexed { i, path ->
            val source = File(path)
            val copy = File(folder, "${System.currentTimeMillis()}-$i-${source.name}")
            source.copyTo(copy, overwrite = true)
            uris.add(FileProvider.getUriForFile(context, authority, copy))
        }
        val tops = mimes.map { it.substringBefore('/') }.toSet()
        val type = when {
            mimes.toSet().size == 1 -> mimes.first()
            tops.size == 1 -> "${tops.first()}/*"
            else -> "*/*"
        }
        val intent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        }
        intent.type = type
        intent.setPackage(pkg)
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        intent.clipData = ClipData.newRawUri("", uris[0]).apply {
            for (u in uris.drop(1)) addItem(ClipData.Item(u))
        }
        if (!text.isNullOrBlank()) intent.putExtra(Intent.EXTRA_TEXT, text)
        if (pkg == "com.whatsapp" || pkg == "com.whatsapp.w4b") {
            titleOf(context, key)?.let { numberFor(context, it) }?.filter { it.isDigit() }
                ?.takeIf { it.length >= 6 }
                ?.let { intent.putExtra("jid", "$it@s.whatsapp.net") }
        }
        return try {
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            false
        }
    }

    /** Forgets a conversation here (the app keeps its own). */
    @Synchronized
    fun delete(context: Context, key: String) {
        val db = db(context)
        db.delete("messages", "key = ?", arrayOf(key))
        db.delete("conversations", "key = ?", arrayOf(key))
        replies.remove(key)
        markReads.remove(key)
        opens.remove(key)
        deleteAvatar(context, key)
        changed(mapOf("kind" to "deleted", "key" to key))
    }
}

/**
 * Android's notification access, granted by the user in Settings: every
 * notification on the phone passes here, and the chats' are filed in
 * [HubStore]. Everything else is ignored and kept nowhere. The listener is
 * truly_notification_access's (the user asked, 2026-11-01: notification
 * access in one package); this handler is named in truly_hub's manifest.
 * The listener catches what a handler throws.
 *
 * (All In One also catches up with trulysuite.com here; the Hub has no
 * account to catch up with.)
 */
object HubNotifications : NotificationHandler {
    override fun posted(service: NotificationListenerService, sbn: StatusBarNotification) {
        HubStore.posted(service, sbn)
        // Clear notifications, "right away" for its app (the user asked,
        // 2026-11-01): once filed, off the shade; never one the Hub did not
        // keep, nor one the app made unclearable (a call, music).
        if (sbn.isClearable && HubStore.isFiled(sbn.key) &&
            HubClearing.modeOf(service, sbn.packageName) == HubClearing.NOW
        ) {
            service.cancelNotification(sbn.key)
        }
    }

    override fun removed(service: NotificationListenerService, sbn: StatusBarNotification, reason: Int) =
        HubStore.removed(service, sbn, reason)

    // The chats already showing when access was given (or the phone
    // restarted) are filed too, with their Reply actions.
    override fun connected(service: NotificationListenerService) {
        for (sbn in service.activeNotifications.orEmpty()) {
            try {
                HubStore.posted(service, sbn)
            } catch (e: Exception) {
                // One odd notification never stops the rest.
            }
        }
    }
}
