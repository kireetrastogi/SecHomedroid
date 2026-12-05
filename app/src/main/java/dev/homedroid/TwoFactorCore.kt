package dev.homedroid

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Two-factor login for the dashboard and the apps' login gates: a code from an authenticator app
 * (TOTP, RFC 6238: HMAC-SHA1, 30-second steps, 6 digits, what every authenticator app uses) after
 * the password, or one of ten single-use recovery codes. No Android here, so it can be tested;
 * [TwoFactor] keeps the secret encrypted with the Android Keystore.
 */
object TwoFactorCore {
    const val DIGITS = 6
    const val STEP_SECONDS = 30L
    /** Codes from the step before and after are taken too: phone and authenticator clocks drift. */
    const val WINDOW = 1
    const val RECOVERY_CODES = 10
    const val ISSUER = "Homedroid"

    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    /** What is stored besides the secret: whether it is on, the last step used, and the recovery code hashes. */
    data class State(val enabled: Boolean = false, val lastStep: Long = -1, val recovery: List<String> = emptyList()) {
        fun json(): String = JSONObject().put("enabled", enabled).put("lastStep", lastStep)
            .put("recovery", JSONArray(recovery)).toString()

        companion object {
            fun parse(s: String?): State = runCatching {
                val o = JSONObject(s!!)
                val r = o.optJSONArray("recovery") ?: JSONArray()
                State(o.optBoolean("enabled"), o.optLong("lastStep", -1), (0 until r.length()).map(r::getString))
            }.getOrDefault(State())
        }
    }

    /** What a code was: a fresh authenticator code (and its step, so it can't be used again), a recovery code, or nothing. */
    sealed class Match {
        data class Totp(val step: Long) : Match()
        data class Recovery(val remaining: List<String>) : Match()
        object None : Match()
    }

    fun newSecret(random: SecureRandom = SecureRandom()): ByteArray = ByteArray(20).also(random::nextBytes)

    fun base32(bytes: ByteArray): String {
        val sb = StringBuilder()
        var buffer = 0
        var bits = 0
        for (b in bytes) {
            buffer = (buffer shl 8) or (b.toInt() and 0xFF)
            bits += 8
            while (bits >= 5) { sb.append(ALPHABET[(buffer shr (bits - 5)) and 31]); bits -= 5 }
        }
        if (bits > 0) sb.append(ALPHABET[(buffer shl (5 - bits)) and 31])
        return sb.toString()
    }

    /** Base32 as authenticator apps show it: spaces, dashes, lowercase and padding are fine. Null if not base32. */
    fun base32Decode(text: String): ByteArray? {
        val clean = text.uppercase().filter { it !in " -=" }
        if (clean.isEmpty() || clean.any { it !in ALPHABET }) return null
        val out = java.io.ByteArrayOutputStream()
        var buffer = 0
        var bits = 0
        for (c in clean) {
            buffer = (buffer shl 5) or ALPHABET.indexOf(c)
            bits += 5
            if (bits >= 8) { out.write((buffer shr (bits - 8)) and 0xFF); bits -= 8 }
        }
        return out.toByteArray()
    }

    fun step(nowMs: Long) = Math.floorDiv(nowMs / 1000, STEP_SECONDS)

    /** The code for [step] (RFC 4226 HOTP with the time step as counter). */
    fun code(secret: ByteArray, step: Long): String {
        val mac = Mac.getInstance("HmacSHA1").apply { init(SecretKeySpec(secret, "HmacSHA1")) }
        val h = mac.doFinal(ByteArray(8) { i -> (step ushr (56 - 8 * i)).toByte() })
        val o = h.last().toInt() and 0x0F
        val n = ((h[o].toInt() and 0x7F) shl 24) or ((h[o + 1].toInt() and 0xFF) shl 16) or
            ((h[o + 2].toInt() and 0xFF) shl 8) or (h[o + 3].toInt() and 0xFF)
        return (n % 1_000_000).toString().padStart(DIGITS, '0')
    }

    /** Digits only, so "123 456" and "123-456" work. */
    fun digits(input: String) = input.filter { !it.isWhitespace() && it != '-' }

    /**
     * The step a correct authenticator code was made for, within [WINDOW] of now, and later than
     * [lastStep]: a code that already logged someone in is refused, so one seen over a shoulder
     * or in a proxy log can't be used again. Null otherwise.
     */
    fun verifyTotp(secret: ByteArray, input: String, nowMs: Long, lastStep: Long): Long? {
        val given = digits(input)
        if (given.length != DIGITS || !given.all(Char::isDigit)) return null
        val now = step(nowMs)
        var found: Long? = null
        // Every candidate is computed and compared in constant time, matched or not.
        for (s in now - WINDOW..now + WINDOW) {
            if (MessageDigest.isEqual(code(secret, s).toByteArray(), given.toByteArray()) && s > lastStep && found == null) found = s
        }
        return found
    }

    /** What to put in a QR code for an authenticator app. */
    fun uri(secret: ByteArray, account: String): String {
        fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
        return "otpauth://totp/${enc(ISSUER)}:${enc(account)}?secret=${base32(secret)}&issuer=${enc(ISSUER)}" +
            "&algorithm=SHA1&digits=$DIGITS&period=$STEP_SECONDS"
    }

    /** Ten recovery codes like "k7q2m-x9fbd": 50 random bits each, shown once and stored only as hashes. */
    fun newRecoveryCodes(random: SecureRandom = SecureRandom()): List<String> = List(RECOVERY_CODES) {
        val s = base32(ByteArray(7).also(random::nextBytes)).take(10).lowercase()
        "${s.take(5)}-${s.drop(5)}"
    }

    /** Recovery codes are compared without case, spaces or dashes. */
    fun recoveryHash(code: String): String {
        val clean = code.lowercase().filter { it.isLetterOrDigit() }
        return MessageDigest.getInstance("SHA-256").digest(clean.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    /** The hashes left once [input] is used, if it is one of [hashes]; each works once. */
    fun useRecovery(hashes: List<String>, input: String): List<String>? {
        if (input.count { it.isLetterOrDigit() } != 10) return null
        val h = recoveryHash(input)
        var hit = false
        for (x in hashes) if (MessageDigest.isEqual(x.toByteArray(), h.toByteArray())) hit = true
        return if (hit) hashes.filter { it != h } else null
    }

    /** An authenticator code or, failing that, a recovery code. */
    fun check(secret: ByteArray, state: State, input: String, nowMs: Long): Match {
        verifyTotp(secret, input, nowMs, state.lastStep)?.let { return Match.Totp(it) }
        useRecovery(state.recovery, input)?.let { return Match.Recovery(it) }
        return Match.None
    }
}
