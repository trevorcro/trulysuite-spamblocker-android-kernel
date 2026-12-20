package com.trulysuite.spamblocker

import android.net.Uri
import android.os.Build
import android.telecom.Call
import android.telecom.CallScreeningService
import androidx.annotation.RequiresApi
import org.unifiedhub.truly_hide_block.HideBlock
import org.unifiedhub.truly_telephony.TimedRules

/**
 * "Go straight to voicemail" and spam filtering (the user asked,
 * 2026-10-21): with the phone's call-screening role, which the user gives
 * Truly Suite Voicemail in its Settings (Android 10+; Android calls it the
 * "Caller ID & spam app"), each incoming call comes here before it rings.
 *
 * [SpamFilter] decides first: a call one of its rules matches rings, rings
 * silently, goes to voicemail or is blocked, as the user chose for that
 * rule, is kept in the Blocked & silenced list, and is never texted a
 * voicemail link. A call no rule matches goes on to "Go straight to
 * voicemail" (all calls, only numbers not in Contacts, or numbers they
 * picked): turned away without ringing, the caller gets the carrier's
 * voicemail, and auto-reply texts them a link as for any missed call.
 * Anything else rings as usual.
 *
 * Every incoming call is kept in the short record, so a voicemail's typed
 * number can be checked against it, with who it is ([CallerId]), said in a
 * notice while it rings. This is also how the app learns of missed calls
 * (the user asked, 2026-11-16: no notification access, no call log): a
 * call let ring is watched by [MissedCalls].
 */
@RequiresApi(Build.VERSION_CODES.Q)
class StraightToVoicemail : CallScreeningService() {
    override fun onScreenCall(details: Call.Details) {
        val allow = CallResponse.Builder().build()
        if (details.callDirection != Call.Details.DIRECTION_INCOMING) {
            respondToCall(details, allow)
            return
        }
        val now = System.currentTimeMillis()
        val number = details.handle?.takeIf { it.scheme == "tel" }
            ?.schemeSpecificPart?.let { Uri.decode(it) }
        val verdict = try {
            SpamFilter.decide(this, details, number)
        } catch (e: Exception) {
            SpamFilter.Verdict(SpamFilter.Action.ALLOW, null, null)
        }
        // Blocked or hidden (truly_hide_block, shared with Truly Suite SMS
        // and the Phone; the user asked, 2026-11-16), before anything else:
        // blocked, turned away with no notice and no call-log row; hidden,
        // allowed but silenced, so on their side it rings and rings. No
        // caller ID notice, no voicemail link (nothing that shows the call
        // was seen); a hidden caller may be told "busy" (never spam).
        when (try {
            HideBlock.onCall(this, number, now, spam = verdict.spam)
        } catch (e: Exception) {
            null
        }) {
            HideBlock.BLOCK -> {
                respondToCall(
                    details,
                    CallResponse.Builder()
                        .setDisallowCall(true)
                        .setRejectCall(true)
                        .setSkipCallLog(true)
                        .setSkipNotification(true)
                        .build(),
                )
                return
            }
            HideBlock.HIDE -> {
                respondToCall(details, CallResponse.Builder().setSilenceCall(true).build())
                return
            }
        }
        // On the phone (the user asked, 2026-11-26): turned away like
        // straight to voicemail, and texted that they will be called back
        // (AutoReply.busy) in place of a voicemail link. A withheld number
        // cannot be texted: it goes on to the rules below.
        val digits = number?.let { AutoReply.digits(it) }.orEmpty()
        if (!verdict.spam && digits.length >= 7 && AutoReply.busyOn(this)) {
            respondToCall(details, respond(SpamFilter.Action.VOICEMAIL))
            val identity = try {
                CallerId.identify(this, details, number)
            } catch (e: Exception) {
                CallerId.Identity(null, false)
            }
            CallerId.writeLast(this, number, identity, null, now)
            AutoReply.busy(this, number!!, identity.name, now)
            return
        }
        // Straight to voicemail for a while, for this number or everyone:
        // the timed rules shared with Truly Suite Phone and SMS
        // (truly_telephony's TimedRules.kt; the user asked, 2026-12-18), one
        // set, read from the shared store's copy here, a rule past its end
        // ignored.
        val timed = if (verdict.spam) {
            null
        } else {
            try {
                TimedRules.callRule(this, number, now)
            } catch (e: Exception) {
                null
            }
        }
        val away: Boolean
        val response = when {
            verdict.spam -> {
                away = verdict.action == SpamFilter.Action.VOICEMAIL || verdict.action == SpamFilter.Action.BLOCK
                respond(verdict.action)
            }
            timed != null -> {
                away = true
                respond(SpamFilter.Action.VOICEMAIL)
            }
            sendAway(number) -> {
                away = true
                respond(SpamFilter.Action.VOICEMAIL)
            }
            else -> {
                away = false
                allow
            }
        }
        respondToCall(details, response)
        // The rule's own reply, once each time it is turned on.
        if (timed != null) TimedRules.onCallTurnedAway(this, timed, number)
        // Who it is (CallerId: Contacts, the carrier's caller name), said
        // while it rings unless turned away, and kept with the call.
        val identity = try {
            CallerId.identify(this, details, number)
        } catch (e: Exception) {
            CallerId.Identity(null, false)
        }
        val name = identity.name
        val ringsAsSpam = verdict.spam &&
            (verdict.action == SpamFilter.Action.ALLOW || verdict.action == SpamFilter.Action.SILENCE)
        if (!away && number != null) {
            CallerId.ringing(this, number, identity, if (ringsAsSpam) verdict.reason else null)
        }
        CallerId.writeLast(this, number, identity, if (verdict.spam) verdict.reason else null, now)
        if (verdict.spam && verdict.action != SpamFilter.Action.ALLOW) {
            SpamFilter.log(this, number, name, verdict, now)
        }
        // A call turned away is a missed call (texted a link unless it is
        // spam); one let ring is kept for checking and watched: if the
        // phone goes back to idle without going off-hook, it was missed
        // (MissedCalls.kt, the phone's call state; no notification access
        // since 2026-11-16).
        AutoReply.called(this, number, name, now, missed = away, source = "screening", spam = verdict.spam)
        if (!away) MissedCalls.watch(this, number, name, now, verdict.spam)
    }

    private fun respond(action: SpamFilter.Action): CallResponse = when (action) {
        SpamFilter.Action.ALLOW -> CallResponse.Builder().build()
        SpamFilter.Action.SILENCE -> CallResponse.Builder().setSilenceCall(true).build()
        SpamFilter.Action.VOICEMAIL -> CallResponse.Builder()
            .setDisallowCall(true)
            .setRejectCall(true)
            .setSkipCallLog(false)
            .setSkipNotification(false)
            .build()
        SpamFilter.Action.BLOCK -> CallResponse.Builder()
            .setDisallowCall(true)
            .setRejectCall(true)
            .setSkipCallLog(true)
            .setSkipNotification(true)
            .build()
    }

    /**
     * Whether "Go straight to voicemail"'s own filters turn away a call
     * from [number] (null or no digits: unknown, private, withheld): private
     * numbers and numbers not in Contacts, each by itself (the user asked,
     * 2026-10-23). Every call and the people chosen are the shared timed
     * rules since 2026-12-18 ([TimedRules], above), with an end and a reply.
     */
    private fun sendAway(number: String?): Boolean {
        val rules = AutoReply.straightRules(this)
        val digits = number?.let { AutoReply.digits(it) }.orEmpty()
        if (digits.isEmpty()) return rules.withheld
        if (rules.notInContacts && !AutoReply.inContacts(this, number!!)) return true
        return false
    }
}
