package dev.homedroid

import org.json.JSONObject
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/**
 * The phone's signature on every MacroPads action it sends a computer (Android-free).
 *
 * The desktop link is plain HTTP, so anyone on the path could otherwise slip actions into the
 * event stream. The phone keeps a P-256 key for the link; pairing shows its [fingerprint] next to
 * the code, the computer checks it and keeps the key, and from then on runs only actions this
 * key signed. Each signature covers the phone, the computer, the action's id and the nonce the
 * computer chose for this event stream, so an action can't be sent to another computer or
 * replayed on a later connection.
 */
object DesktopSigning {
    const val VERSION = 1
    private const val CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    private val SPKI_P256_PREFIX = hex("3059301306072a8648ce3d020106082a8648ce3d030107034200")
    private val NONCE = Regex("[0-9a-f]{32}")

    class Signer(private val key: PrivateKey, public: PublicKey) {
        /** The public key as an uncompressed point (65 bytes, 0x04 ‖ x ‖ y). */
        val point: ByteArray = point(public.encoded)
        val publicHex: String = hex(point)
        val fingerprint: String = fingerprint(point)

        /** A raw r ‖ s ECDSA-SHA256 signature of [payload], as hex. */
        fun sign(payload: ByteArray): String =
            hex(raw(Signature.getInstance("SHA256withECDSA").run { initSign(key); update(payload); sign() }))
    }

    fun newKeyPair(): java.security.KeyPair =
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    /** The point inside a P-256 SubjectPublicKeyInfo (what PublicKey.encoded returns). */
    fun point(spki: ByteArray): ByteArray {
        require(spki.size == SPKI_P256_PREFIX.size + 65 && spki.copyOfRange(0, SPKI_P256_PREFIX.size).contentEquals(SPKI_P256_PREFIX)) {
            "not a P-256 public key"
        }
        return spki.copyOfRange(SPKI_P256_PREFIX.size, spki.size).also { require(it[0] == 4.toByte()) { "not an uncompressed point" } }
    }

    /** The first 80 bits of SHA-256(point) in Crockford base32, in four groups: "7K2Q-9XMB-…". */
    fun fingerprint(point: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(point)
        var bits = BigInteger(1, digest.copyOfRange(0, 10))
        val chars = CharArray(16)
        for (i in 15 downTo 0) { chars[i] = CROCKFORD[bits.and(BigInteger.valueOf(31)).toInt()]; bits = bits.shiftRight(5) }
        return String(chars).chunked(4).joinToString("-")
    }

    /** A DER ECDSA signature (SEQUENCE of two INTEGERs) as 64 bytes r ‖ s. */
    fun raw(der: ByteArray): ByteArray {
        var i = 0
        fun byte() = der[i++].toInt() and 0xff
        fun length(): Int { val l = byte(); return if (l < 0x80) l else (0 until (l and 0x7f)).fold(0) { a, _ -> (a shl 8) or byte() } }
        require(byte() == 0x30) { "not a signature" }; length()
        fun integer(): ByteArray {
            require(byte() == 0x02) { "not a signature" }
            val n = length(); val v = der.copyOfRange(i, i + n); i += n
            val trimmed = v.dropWhile { it == 0.toByte() }.toByteArray()
            require(trimmed.size <= 32) { "not a P-256 signature" }
            return ByteArray(32 - trimmed.size) + trimmed
        }
        return integer() + integer()
    }

    fun validNonce(nonce: String?) = nonce != null && NONCE.matches(nonce)

    /**
     * The action as it goes down the event stream: the signed text and its signature. The
     * computer verifies the exact bytes of "signed" before it parses them.
     */
    fun wire(signer: Signer, phoneId: String, computerId: String, nonce: String, id: String, action: JSONObject): JSONObject {
        val payload = JSONObject().put("v", VERSION).put("phone", phoneId).put("computer", computerId)
            .put("nonce", nonce).put("id", id).put("action", action).toString()
        return JSONObject().put("type", "action").put("id", id).put("signed", payload)
            .put("sig", signer.sign(payload.toByteArray(Charsets.UTF_8)))
    }

    fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
