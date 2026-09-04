package com.example.bigspacekeyboard

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Telephony

/**
 * Words that mean "the number next to me is a one-time code". A message without one of these is
 * not offered at all, however code-shaped its digits look: a delivery notice, an order number and
 * a bank balance are all four to eight digits sitting in Korean text, and putting any of them on
 * the paste strip would be worse than putting nothing there.
 *
 * Longest first, because the matcher takes the first alternative that fits and "인증번호" is a
 * better anchor than the "인증" inside it.
 */
private val KEYWORD = Regex(
    listOf(
        "인증번호", "인증 번호", "인증코드", "인증 코드", "확인번호", "확인 번호",
        "승인번호", "승인 번호", "보안코드", "보안번호", "임시비밀번호", "일회용", "인증",
        "verification", "verify", "passcode", "one-time", "otp", "code", "pin",
    ).joinToString("|"),
    RegexOption.IGNORE_CASE,
)

/**
 * Digit runs that are never a code, blanked out before the search so they cannot be picked and
 * cannot split a real one. Blanking keeps the string length, so every index found afterwards
 * still points at the same character of the original message.
 */
private val NOISE = Regex(
    """https?://\S+""" +
        """|\d{2,4}-\d{3,4}-\d{4}""" + // 010-1234-5678
        """|\d{3,4}-\d{4}""" +         // 1588-1234
        """|\d{4}-\d{2}-\d{2}""" +     // 2026-08-27
        """|\d+[,.]\d+"""              // 3,500  1.5
)

/** A standalone run of digits: letters or more digits on either side mean it is part of a word. */
private val DIGITS = Regex("""(?<![0-9A-Za-z])\d{4,8}(?![0-9A-Za-z])""")

/** A number followed by one of these is a quantity, not a code. */
private val UNIT = Regex("""^\s*(원|월|일|시|분|초|년|명|개|건|회|번째|점|위|%|kg|km|mb|gb)""")

/** How far from the keyword a code may sit, in characters. */
private const val WINDOW = 50

/** Added to the distance of a code that comes *before* its keyword, which is the rarer shape. */
private const val BEHIND_PENALTY = 30

/** Taken off the distance of a bracketed code — `[123456]` is about as explicit as it gets. */
private const val BRACKET_BONUS = 25

private const val OPEN_BRACKETS = "[({<【〔"
private const val CLOSE_BRACKETS = "])}>】〕"

/**
 * The one-time code in [body], or null if the message does not appear to carry one.
 *
 * Kept as a plain function over a plain string so the whole judgement can be unit-tested without
 * a phone: everything Android-specific lives in [SmsCodeReceiver], which does nothing but hand
 * the message text to this.
 *
 * The rule is deliberately conservative in both directions. A keyword is required, so ordinary
 * messages never light the strip up; and among the candidates the winner is the one nearest its
 * keyword, so `인증번호 [583920] 3분 이내 입력` gives up the six digits rather than the three.
 */
internal fun extractVerificationCode(body: String): String? {
    val masked = NOISE.replace(body) { " ".repeat(it.value.length) }
    val keywords = KEYWORD.findAll(masked).map { it.range.first to it.range.last + 1 }.toList()
    if (keywords.isEmpty()) return null

    var best: String? = null
    var bestScore = Int.MAX_VALUE
    for (match in DIGITS.findAll(masked)) {
        val start = match.range.first
        val end = match.range.last + 1
        if (UNIT.containsMatchIn(masked.substring(end, minOf(end + 4, masked.length)))) continue

        val distance = keywords.minOf { (keyStart, keyEnd) ->
            if (start >= keyEnd) start - keyEnd else keyStart - end + BEHIND_PENALTY
        }
        if (distance > WINDOW) continue

        val bracketed = masked.getOrNull(start - 1)?.let { it in OPEN_BRACKETS } == true &&
            masked.getOrNull(end)?.let { it in CLOSE_BRACKETS } == true
        val score = distance - if (bracketed) BRACKET_BONUS else 0
        if (score < bestScore) {
            bestScore = score
            best = match.value
        }
    }
    return best
}

/**
 * The most recent code, held for [LIFETIME_MS] and then gone.
 *
 * It is written to disk rather than kept in a field because the two ends of this feature are not
 * reliably the same process. A text arriving while the keyboard is hidden starts the app just
 * long enough to run the receiver, and Android is free to kill it again as soon as that returns —
 * which is exactly the case the feature exists for, since the code is wanted a moment later when
 * the keyboard comes up.
 *
 * Time is measured with [SystemClock.elapsedRealtime] so that changing the clock cannot extend a
 * code's life. A reboot resets it to zero, which reads as a negative age and counts as expired.
 */
object SmsCodeInbox {

    /** Long enough to walk back to the app, short enough that a stale code never surprises. */
    const val LIFETIME_MS = 5 * 60_000L

    private const val FILE = "sms_code"
    private const val CODE = "code"
    private const val ARRIVED_AT = "arrived_at"

    /** Set by the keyboard while it is on screen, so a code arriving can appear straight away. */
    var onChange: (() -> Unit)? = null

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun offer(context: Context, code: String) {
        prefs(context).edit()
            .putString(CODE, code)
            .putLong(ARRIVED_AT, SystemClock.elapsedRealtime())
            .apply()
        onChange?.invoke()
    }

    /** The code if one is still fresh, else null. */
    fun peek(context: Context): String? {
        val p = prefs(context)
        val code = p.getString(CODE, null) ?: return null
        return if (remainingMs(p.getLong(ARRIVED_AT, 0L)) > 0L) code else null
    }

    /** Milliseconds until the current code stops being offered; 0 when there is nothing to offer. */
    fun freshnessMs(context: Context): Long {
        val p = prefs(context)
        p.getString(CODE, null) ?: return 0L
        return remainingMs(p.getLong(ARRIVED_AT, 0L))
    }

    fun clear(context: Context) {
        prefs(context).edit().remove(CODE).remove(ARRIVED_AT).apply()
    }

    private fun remainingMs(arrivedAt: Long): Long {
        val age = SystemClock.elapsedRealtime() - arrivedAt
        return if (age < 0L) 0L else (LIFETIME_MS - age).coerceAtLeast(0L)
    }
}

/**
 * Catches incoming texts and keeps the code out of them.
 *
 * Nothing else is read, stored or sent: a message with no verification keyword leaves no trace at
 * all, and the one code that is kept is overwritten by the next and expires by itself.
 */
class SmsCodeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        // A long text arrives split into parts; joined back together, because the code can be
        // sitting across the seam.
        val body = runCatching {
            Telephony.Sms.Intents.getMessagesFromIntent(intent)
                .orEmpty()
                .joinToString("") { it?.displayMessageBody.orEmpty() }
        }.getOrNull().orEmpty()
        if (body.isEmpty()) return
        val code = extractVerificationCode(body) ?: return
        SmsCodeInbox.offer(context, code)
    }
}
