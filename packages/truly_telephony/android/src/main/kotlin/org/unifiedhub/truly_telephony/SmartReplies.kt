package org.unifiedhub.truly_telephony

import com.google.mlkit.nl.smartreply.SmartReply
import com.google.mlkit.nl.smartreply.SmartReplySuggestionResult
import com.google.mlkit.nl.smartreply.TextMessage

/**
 * ML Kit's Smart Reply for the SMS settings' smart replies (SmsChannel.kt),
 * worked out on the phone; its model is inside the app (truly_telephony
 * 2026-10-21: every app that texts has it).
 */
object SmartReplies {
    class Line(val text: String, val at: Long, val mine: Boolean, val sender: String)

    /** Made once and kept. */
    private val client by lazy { SmartReply.getClient() }

    /** Up to three replies to [lines], oldest first; empty when there are none. */
    fun suggest(lines: List<Line>, done: (List<String>) -> Unit) {
        val conversation = lines.map {
            if (it.mine) {
                TextMessage.createForLocalUser(it.text, it.at)
            } else {
                TextMessage.createForRemoteUser(it.text, it.at, it.sender)
            }
        }
        client.suggestReplies(conversation)
            .addOnSuccessListener { answer ->
                done(
                    if (answer.status == SmartReplySuggestionResult.STATUS_SUCCESS) {
                        answer.suggestions.map { it.text }
                    } else {
                        emptyList()
                    },
                )
            }
            .addOnFailureListener { done(emptyList()) }
    }
}
