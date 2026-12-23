package org.unifiedhub.truly_telephony

import java.io.ByteArrayOutputStream
import java.nio.charset.Charset

/**
 * Just enough of the MMS wire format (OMA MMS Encapsulation, over WAP's
 * WSP encoding) to take in and send picture and group messages:
 *
 *   read:  m-notification-ind (the push that a message is waiting) and
 *          m-retrieve-conf (the message itself, once downloaded)
 *   write: m-send-req (a message to send) and m-notifyresp-ind (telling
 *          the carrier a message was fetched)
 *
 * Android's own codec (com.google.android.mms.pdu) is hidden from apps.
 * Every WSP value is one of three shapes, which is what lets unknown
 * headers be skipped safely: a short integer (a byte 0x80 and up), a
 * length and that many bytes (0x00–0x1F), or text up to a zero byte.
 */
object MmsPdu {
    // X-Mms-Message-Type values.
    const val SEND_REQ = 0x80
    const val NOTIFICATION_IND = 0x82
    const val NOTIFYRESP_IND = 0x83
    const val RETRIEVE_CONF = 0x84

    // MMS header fields, as they appear on the wire (code | 0x80).
    private const val H_BCC = 0x81
    private const val H_CC = 0x82
    private const val H_CONTENT_LOCATION = 0x83
    private const val H_CONTENT_TYPE = 0x84
    private const val H_DATE = 0x85
    private const val H_FROM = 0x89
    private const val H_MESSAGE_ID = 0x8B
    private const val H_MESSAGE_TYPE = 0x8C
    private const val H_MMS_VERSION = 0x8D
    private const val H_MESSAGE_SIZE = 0x8E
    private const val H_STATUS = 0x95
    private const val H_SUBJECT = 0x96
    private const val H_TO = 0x97
    private const val H_TRANSACTION_ID = 0x98

    // Part headers (WSP header codes | 0x80).
    private const val P_CONTENT_LOCATION = 0x8E
    private const val P_CONTENT_ID = 0xC0

    // Content-Type parameters (WSP well-known parameters | 0x80).
    private const val PARAM_CHARSET = 0x81
    private const val PARAM_TYPE_V1 = 0x83
    private const val PARAM_NAME_V1 = 0x85
    private const val PARAM_FILENAME_V1 = 0x86
    private const val PARAM_TYPE = 0x89
    private const val PARAM_START = 0x8A
    private const val PARAM_NAME = 0x97
    private const val PARAM_FILENAME = 0x98
    private const val PARAM_START_V14 = 0x99

    const val VERSION_1_2 = 0x92
    const val UTF8 = 106

    /** WSP's well-known content types, by their number. */
    private val CONTENT_TYPES = arrayOf(
        "*/*", "text/*", "text/html", "text/plain", "text/x-hdml", "text/x-ttml",
        "text/x-vCalendar", "text/x-vCard", "text/vnd.wap.wml", "text/vnd.wap.wmlscript",
        "text/vnd.wap.wta-event", "multipart/*", "multipart/mixed", "multipart/form-data",
        "multipart/byterantes", "multipart/alternative", "application/*", "application/java-vm",
        "application/x-www-form-urlencoded", "application/x-hdmlc", "application/vnd.wap.wmlc",
        "application/vnd.wap.wmlscriptc", "application/vnd.wap.wta-eventc",
        "application/vnd.wap.uaprof", "application/vnd.wap.wtls-ca-certificate",
        "application/vnd.wap.wtls-user-certificate", "application/x-x509-ca-cert",
        "application/x-x509-user-cert", "image/*", "image/gif", "image/jpeg", "image/tiff",
        "image/png", "image/vnd.wap.wbmp", "application/vnd.wap.multipart.*",
        "application/vnd.wap.multipart.mixed", "application/vnd.wap.multipart.form-data",
        "application/vnd.wap.multipart.byteranges", "application/vnd.wap.multipart.alternative",
        "application/xml", "text/xml", "application/vnd.wap.wbxml",
        "application/x-x968-cross-cert", "application/x-x968-ca-cert",
        "application/x-x968-user-cert", "text/vnd.wap.si", "application/vnd.wap.sic",
        "text/vnd.wap.sl", "application/vnd.wap.slc", "text/vnd.wap.co",
        "application/vnd.wap.coc", "application/vnd.wap.multipart.related",
        "application/vnd.wap.sia", "text/vnd.wap.connectivity-xml",
        "application/vnd.wap.connectivity-wbxml", "application/pkcs7-mime",
        "application/vnd.wap.hashed-certificate", "application/vnd.wap.signed-certificate",
        "application/vnd.wap.cert-response", "application/xhtml+xml", "application/wml+xml",
        "text/css", "application/vnd.wap.mms-message", "application/vnd.wap.rollover-certificate",
    )

    const val MULTIPART_RELATED = "application/vnd.wap.multipart.related"
    const val MULTIPART_MIXED = "application/vnd.wap.multipart.mixed"
    const val SMIL = "application/smil"

    /** The charsets MMS texts arrive in, by their IANA MIBenum. */
    fun charsetName(mib: Int): String = when (mib) {
        3 -> "US-ASCII"
        4 -> "ISO-8859-1"
        17 -> "Shift_JIS"
        106 -> "UTF-8"
        1000 -> "UTF-16BE"
        1013 -> "UTF-16BE"
        1014 -> "UTF-16LE"
        1015 -> "UTF-16"
        2026 -> "Big5"
        2025 -> "GB2312"
        113 -> "GBK"
        36 -> "KS_C_5601-1987"
        else -> "UTF-8"
    }

    fun decodeText(bytes: ByteArray, mib: Int): String = try {
        String(bytes, Charset.forName(charsetName(mib)))
    } catch (e: Exception) {
        String(bytes, Charsets.UTF_8)
    }

    // ------------------------------------------------------------------ read

    class Part(
        val contentType: String,
        val charset: Int,
        val name: String?,
        val contentId: String?,
        val contentLocation: String?,
        val data: ByteArray,
    ) {
        val isText get() = contentType.equals("text/plain", true)
        val isSmil get() = contentType.equals(SMIL, true)
        fun text(): String = decodeText(data, charset)
    }

    class Message(
        val type: Int,
        val transactionId: String?,
        val messageId: String?,
        val contentLocation: String?,
        val from: String?,
        val to: List<String>,
        val cc: List<String>,
        val subject: String?,
        /** Seconds since 1970, as MMS counts them. */
        val date: Long,
        val size: Long,
        val contentType: String?,
        val parts: List<Part>,
    )

    private class Reader(val b: ByteArray) {
        var i = 0
        val more get() = i < b.size
        fun peek() = b[i].toInt() and 0xFF
        fun byte() = b[i++].toInt() and 0xFF

        fun uintvar(): Long {
            var value = 0L
            while (true) {
                val x = byte()
                value = (value shl 7) or (x and 0x7F).toLong()
                if (x and 0x80 == 0) return value
            }
        }

        /** Value-length: 0–30 as it is, 31 then a uintvar. */
        fun valueLength(): Int {
            val x = byte()
            return if (x < 31) x else uintvar().toInt()
        }

        /** Text-string, Token-text or Quoted-string, without its end. */
        fun textBytes(): ByteArray {
            if (peek() == 0x7F || peek() == 0x22) i++ // Quote.
            val start = i
            while (i < b.size && b[i].toInt() != 0) i++
            val out = b.copyOfRange(start, i)
            if (i < b.size) i++ // The zero.
            return out
        }

        fun text(): String = String(textBytes(), Charsets.ISO_8859_1)

        /** Long-integer: a length, then that many bytes, big-endian. */
        fun longInteger(): Long {
            val n = byte()
            var value = 0L
            repeat(n) { value = (value shl 8) or byte().toLong() }
            return value
        }

        /** Integer-value: a short integer or a long one. */
        fun integer(): Long = if (peek() >= 0x80) (byte() and 0x7F).toLong() else longInteger()

        /** Encoded-string-value: plain text, or a length, a charset and text. */
        fun encodedString(): String {
            if (peek() < 0x20) {
                val length = valueLength()
                val end = i + length
                val charset = integer().toInt()
                val raw = textBytes()
                i = end
                return decodeText(raw, charset)
            }
            return String(textBytes(), Charsets.UTF_8)
        }

        /** Skips one value of any shape. */
        fun skipValue() {
            val x = peek()
            when {
                x >= 0x80 -> i++
                x < 0x20 -> {
                    val length = valueLength()
                    i += length
                }
                else -> textBytes()
            }
        }

        /** A Content-Type value: the type and its parameters. */
        fun contentType(): Pair<String, Map<Int, Any>> {
            val params = HashMap<Int, Any>()
            val x = peek()
            if (x >= 0x80) return Pair(wellKnownType(byte() and 0x7F), params)
            if (x >= 0x20) return Pair(text(), params)
            val length = valueLength()
            val end = i + length
            val type = when {
                peek() >= 0x80 -> wellKnownType(byte() and 0x7F)
                peek() < 0x20 -> wellKnownType(longInteger().toInt())
                else -> text()
            }
            while (i < end) {
                val token = peek()
                if (token >= 0x80) {
                    i++
                    when (token) {
                        PARAM_CHARSET -> params[PARAM_CHARSET] =
                            if (peek() >= 0x20 && peek() < 0x80) { text(); UTF8 } else integer().toInt()
                        PARAM_TYPE, PARAM_TYPE_V1 -> params[PARAM_TYPE] =
                            if (peek() >= 0x80) wellKnownType(byte() and 0x7F)
                            else if (peek() < 0x20) wellKnownType(integer().toInt()) else text()
                        PARAM_START, PARAM_START_V14 -> params[PARAM_START] = text()
                        PARAM_NAME, PARAM_NAME_V1, PARAM_FILENAME, PARAM_FILENAME_V1 ->
                            params[PARAM_NAME] = if (peek() < 0x20) encodedString() else text()
                        else -> skipValue()
                    }
                } else if (token < 0x20) {
                    // A parameter numbered with a long integer: skip it and its value.
                    longInteger()
                    skipValue()
                } else {
                    // Untyped: a name then a value.
                    val name = text().lowercase()
                    val value = if (peek() >= 0x80 || peek() < 0x20) {
                        skipValue(); null
                    } else text()
                    if (value != null) when (name) {
                        "name", "filename" -> params[PARAM_NAME] = value
                        "start" -> params[PARAM_START] = value
                        "type" -> params[PARAM_TYPE] = value
                        "charset" -> params[PARAM_CHARSET] = charsetMib(value)
                    }
                }
            }
            i = end
            return Pair(type, params)
        }
    }

    private fun wellKnownType(n: Int) = CONTENT_TYPES.getOrElse(n) { "application/octet-stream" }

    private fun charsetMib(name: String) = when (name.lowercase()) {
        "us-ascii" -> 3
        "iso-8859-1" -> 4
        "utf-16" -> 1015
        else -> UTF8
    }

    /** An address as MMS writes it, "+15550100/TYPE=PLMN", as a plain number. */
    fun plainAddress(raw: String): String = raw.substringBefore("/TYPE=").trim()

    /** Reads a PDU: its headers and, for a retrieved message, its parts. */
    fun parse(pdu: ByteArray): Message {
        val r = Reader(pdu)
        var type = 0
        var transactionId: String? = null
        var messageId: String? = null
        var contentLocation: String? = null
        var from: String? = null
        val to = mutableListOf<String>()
        val cc = mutableListOf<String>()
        var subject: String? = null
        var date = 0L
        var size = 0L
        var contentType: String? = null
        var parts: List<Part> = emptyList()

        while (r.more) {
            val field = r.byte()
            if (field < 0x80) {
                // An application header: its name was this and the text after.
                r.i--
                r.text()
                r.text()
                continue
            }
            when (field) {
                H_MESSAGE_TYPE -> type = r.byte()
                H_TRANSACTION_ID -> transactionId = r.text()
                H_MESSAGE_ID -> messageId = r.text()
                H_CONTENT_LOCATION -> contentLocation = r.text()
                H_SUBJECT -> subject = r.encodedString()
                H_TO -> to.add(plainAddress(r.encodedString()))
                H_CC -> cc.add(plainAddress(r.encodedString()))
                H_BCC -> r.encodedString()
                H_DATE -> date = r.longInteger()
                H_MESSAGE_SIZE -> size = r.integer()
                H_FROM -> {
                    val length = r.valueLength()
                    val end = r.i + length
                    if (r.peek() == 0x80) {
                        r.i++
                        from = plainAddress(r.encodedString())
                    }
                    r.i = end
                }
                H_CONTENT_TYPE -> {
                    // The last header: the body follows.
                    contentType = r.contentType().first
                    parts = if (contentType.contains("multipart")) {
                        multipart(r)
                    } else {
                        listOf(Part(contentType, UTF8, null, null, null, pdu.copyOfRange(r.i, pdu.size)))
                    }
                    r.i = pdu.size
                }
                else -> r.skipValue()
            }
        }
        return Message(type, transactionId, messageId, contentLocation, from, to, cc, subject, date, size, contentType, parts)
    }

    private fun multipart(r: Reader): List<Part> {
        val count = r.uintvar().toInt()
        val parts = mutableListOf<Part>()
        repeat(count) {
            if (!r.more) return parts
            val headersLength = r.uintvar().toInt()
            val dataLength = r.uintvar().toInt()
            val headersEnd = r.i + headersLength
            val (type, params) = r.contentType()
            var contentId: String? = null
            var location: String? = null
            while (r.i < headersEnd) {
                val header = r.peek()
                if (header >= 0x80) {
                    r.i++
                    when (header) {
                        P_CONTENT_ID -> contentId = r.text()
                        P_CONTENT_LOCATION -> location = r.text()
                        else -> r.skipValue()
                    }
                } else {
                    // Name: value, as text.
                    val name = r.text().lowercase()
                    val value = if (r.peek() >= 0x80 || r.peek() < 0x20) { r.skipValue(); null } else r.text()
                    if (name == "content-id") contentId = value
                    if (name == "content-location") location = value
                }
            }
            r.i = headersEnd
            val end = minOf(r.i + dataLength, r.b.size)
            val data = r.b.copyOfRange(r.i, end)
            r.i = end
            if (type.contains("multipart")) {
                // A multipart inside the multipart: its parts are this message's.
                parts.addAll(multipart(Reader(data)))
            } else {
                parts.add(
                    Part(
                        contentType = type,
                        charset = (params[PARAM_CHARSET] as? Int) ?: UTF8,
                        name = params[PARAM_NAME] as? String,
                        contentId = contentId?.trim('<', '>'),
                        contentLocation = location,
                        data = data,
                    ),
                )
            }
        }
        return parts
    }

    // ----------------------------------------------------------------- write

    private class Writer {
        val out = ByteArrayOutputStream()
        fun byte(x: Int) = out.write(x)
        fun bytes(x: ByteArray) = out.write(x)

        fun uintvar(value: Long) {
            val groups = ArrayList<Int>()
            var v = value
            do {
                groups.add((v and 0x7F).toInt())
                v = v shr 7
            } while (v > 0)
            for (k in groups.indices.reversed()) byte(groups[k] or if (k > 0) 0x80 else 0)
        }

        fun valueLength(n: Int) {
            if (n < 31) byte(n) else {
                byte(31)
                uintvar(n.toLong())
            }
        }

        fun text(s: String) {
            val raw = s.toByteArray(Charsets.UTF_8)
            if (raw.isNotEmpty() && (raw[0].toInt() and 0xFF) >= 0x80) byte(0x7F)
            bytes(raw)
            byte(0)
        }

        fun quoted(s: String) {
            byte(0x22)
            bytes(s.toByteArray(Charsets.UTF_8))
            byte(0)
        }

        /** Encoded-string-value in UTF-8: a length, the charset, the text. */
        fun encodedString(s: String) {
            val raw = s.toByteArray(Charsets.UTF_8)
            valueLength(1 + raw.size + 1)
            byte(UTF8 or 0x80)
            bytes(raw)
            byte(0)
        }

        fun bytes() = out.toByteArray()
    }

    /** One part of a message to send. */
    class OutPart(val contentType: String, val name: String, val data: ByteArray, val charset: Int? = null) {
        val contentId get() = name.substringBefore('.')
    }

    /** The SMIL that lays out [parts] one after another: what most phones expect. */
    fun smil(parts: List<OutPart>): OutPart {
        val body = StringBuilder()
        for (p in parts) {
            val tag = when {
                p.contentType.startsWith("image/") -> "img src=\"${p.name}\" region=\"Image\""
                p.contentType.startsWith("video/") -> "video src=\"${p.name}\" region=\"Image\""
                p.contentType.startsWith("audio/") -> "audio src=\"${p.name}\""
                p.contentType.startsWith("text/") -> "text src=\"${p.name}\" region=\"Text\""
                else -> "ref src=\"${p.name}\""
            }
            body.append("<par dur=\"5000ms\"><$tag/></par>")
        }
        val xml = "<smil><head><layout><root-layout/>" +
            "<region id=\"Image\" fit=\"meet\" top=\"0\" left=\"0\" height=\"80%\" width=\"100%\"/>" +
            "<region id=\"Text\" top=\"80%\" left=\"0\" height=\"20%\" width=\"100%\"/>" +
            "</layout></head><body>$body</body></smil>"
        return OutPart(SMIL, "smil.xml", xml.toByteArray(Charsets.UTF_8), UTF8)
    }

    /**
     * An m-send-req to [to], with a SMIL part first and then [parts].
     * From is left for the carrier to fill in (insert-address-token).
     */
    fun sendRequest(transactionId: String, to: List<String>, subject: String?, parts: List<OutPart>): ByteArray {
        val w = Writer()
        w.byte(H_MESSAGE_TYPE); w.byte(SEND_REQ)
        w.byte(H_TRANSACTION_ID); w.text(transactionId)
        w.byte(H_MMS_VERSION); w.byte(VERSION_1_2)
        w.byte(H_FROM); w.byte(1); w.byte(0x81)
        for (address in to) {
            w.byte(H_TO)
            w.encodedString(if (address.contains('@')) address else "$address/TYPE=PLMN")
        }
        if (!subject.isNullOrBlank()) {
            w.byte(H_SUBJECT); w.encodedString(subject)
        }
        // Message class personal, no delivery or read reports.
        w.byte(0x8A); w.byte(0x80)
        w.byte(0x86); w.byte(0x81)
        w.byte(0x90); w.byte(0x81)

        val smil = smil(parts)
        val all = listOf(smil) + parts

        // Content-Type: multipart/related; start=<smil>; type=application/smil
        val type = Writer()
        type.byte(0x33 or 0x80)
        type.byte(PARAM_START); type.text("<${smil.contentId}>")
        type.byte(PARAM_TYPE); type.text(SMIL)
        val typeBytes = type.bytes()
        w.byte(H_CONTENT_TYPE); w.valueLength(typeBytes.size); w.bytes(typeBytes)

        w.uintvar(all.size.toLong())
        for (part in all) {
            val headers = Writer()
            val ct = Writer()
            val known = CONTENT_TYPES.indexOf(part.contentType)
            if (known >= 0) ct.byte(known or 0x80) else ct.text(part.contentType)
            if (part.charset != null) {
                ct.byte(PARAM_CHARSET); ct.byte(part.charset or 0x80)
            }
            ct.byte(PARAM_NAME_V1); ct.text(part.name)
            val ctBytes = ct.bytes()
            headers.valueLength(ctBytes.size); headers.bytes(ctBytes)
            headers.byte(P_CONTENT_ID); headers.quoted("<${part.contentId}>")
            headers.byte(P_CONTENT_LOCATION); headers.text(part.name)
            val headerBytes = headers.bytes()
            w.uintvar(headerBytes.size.toLong())
            w.uintvar(part.data.size.toLong())
            w.bytes(headerBytes)
            w.bytes(part.data)
        }
        return w.bytes()
    }

    /** m-notifyresp-ind: the message with [transactionId] was fetched. */
    fun notifyResponse(transactionId: String): ByteArray {
        val w = Writer()
        w.byte(H_MESSAGE_TYPE); w.byte(NOTIFYRESP_IND)
        w.byte(H_TRANSACTION_ID); w.text(transactionId)
        w.byte(H_MMS_VERSION); w.byte(VERSION_1_2)
        w.byte(H_STATUS); w.byte(0x81) // Retrieved.
        return w.bytes()
    }
}
