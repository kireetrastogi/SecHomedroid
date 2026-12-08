package dev.homedroid

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.URI
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.RSAPublicKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * Passkeys (WebAuthn level 2) for the dashboard login, without a library: the browser asks the
 * phone's or computer's authenticator (fingerprint, face or screen lock) to make a key pair for
 * this site, and later to sign a challenge with it. Only what a relying party must check is here:
 * the challenge, the origin, the site (rpId), "user present" and "user verified", the signature,
 * and the signature counter. Attestation is not asked for ("none"), so no vendor roots are needed.
 * No Android, so it can be tested.
 */
object WebAuthnCore {
    /** ES256 (P-256) and RS256, what every platform authenticator offers. */
    const val ES256 = -7
    const val RS256 = -257
    val ALGORITHMS = listOf(ES256, RS256)

    private const val FLAG_UP = 0x01
    private const val FLAG_UV = 0x04
    private const val FLAG_AT = 0x40

    class Invalid(message: String) : IllegalArgumentException(message)

    /** A registered passkey: its id, public key (X.509 DER), algorithm and last signature counter. */
    data class Credential(val id: ByteArray, val publicKey: ByteArray, val alg: Int, val signCount: Long) {
        override fun equals(other: Any?) = other is Credential && id.contentEquals(other.id) && publicKey.contentEquals(other.publicKey) &&
            alg == other.alg && signCount == other.signCount
        override fun hashCode() = id.contentHashCode()
    }

    // --- base64url ----------------------------------------------------------------------------

    fun b64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    fun unb64(s: String): ByteArray = try { Base64.getUrlDecoder().decode(s.trimEnd('=')) } catch (e: IllegalArgumentException) { throw Invalid("not base64url") }

    // --- the site -----------------------------------------------------------------------------

    /**
     * The origin a browser calls this request from, and the site a passkey belongs to: an https
     * origin whose host and port are the request's own (so a page elsewhere can't use it), and a
     * domain name, never an IP address, which browsers don't allow for passkeys either.
     */
    fun site(origin: String?, host: String?): Pair<String, String>? {
        val o = origin?.trim().orEmpty()
        if (!o.startsWith("https://") || host.isNullOrBlank()) return null
        val uri = try { URI(o) } catch (_: Exception) { return null }
        val name = uri.host?.lowercase() ?: return null
        if (uri.rawPath?.isNotEmpty() == true || uri.rawQuery != null || uri.rawUserInfo != null) return null
        val authority = if (uri.port in listOf(-1, 443)) name else "$name:${uri.port}"
        if (!host.trim().lowercase().removeSuffix(":443").equals(authority, ignoreCase = true)) return null
        if (TlsCore.isIp(name.trim('[', ']')) || '.' !in name) return null
        return o.removeSuffix("/") to name
    }

    // --- CBOR (RFC 8949): just what authenticators send ------------------------------------------

    class Cbor(private val b: ByteArray) {
        var pos = 0
        fun read(): Any? {
            if (pos >= b.size) throw Invalid("truncated CBOR")
            val ib = b[pos++].toInt() and 0xFF
            val major = ib shr 5
            val info = ib and 0x1F
            if (major == 7) return when (info) { 20 -> false; 21 -> true; 22, 23 -> null; else -> throw Invalid("unsupported CBOR value") }
            val n = length(info)
            return when (major) {
                0 -> n
                1 -> -1 - n
                2 -> bytes(n)
                3 -> String(bytes(n), Charsets.UTF_8)
                4 -> List(count(n)) { read() }
                5 -> LinkedHashMap<Any?, Any?>().also { m -> repeat(count(n)) { m[read()] = read() } }
                else -> throw Invalid("unsupported CBOR type")
            }
        }
        private fun length(info: Int): Long = when {
            info < 24 -> info.toLong()
            info == 24 -> uint(1); info == 25 -> uint(2); info == 26 -> uint(4); info == 27 -> uint(8)
            else -> throw Invalid("indefinite CBOR lengths aren't used by authenticators")
        }
        private fun uint(n: Int): Long {
            if (pos + n > b.size) throw Invalid("truncated CBOR")
            var v = 0L
            repeat(n) { v = (v shl 8) or (b[pos++].toLong() and 0xFF) }
            if (v < 0) throw Invalid("CBOR number too large")
            return v
        }
        private fun count(n: Long): Int = if (n in 0..4096) n.toInt() else throw Invalid("CBOR item too large")
        private fun bytes(n: Long): ByteArray {
            if (n < 0 || pos + n > b.size) throw Invalid("truncated CBOR")
            return b.copyOfRange(pos, pos + n.toInt()).also { pos += n.toInt() }
        }
    }

    // --- keys ---------------------------------------------------------------------------------

    /** A COSE public key (RFC 9053) as X.509 DER, with its algorithm. */
    fun coseKey(cose: Map<*, *>): Pair<ByteArray, Int> {
        val kty = (cose[1L] as? Long)?.toInt()
        val alg = (cose[3L] as? Long)?.toInt() ?: throw Invalid("the key names no algorithm")
        val key: PublicKey = when {
            kty == 2 && alg == ES256 -> {
                if (cose[-1L] != 1L) throw Invalid("only the P-256 curve is accepted")
                val x = cose[-2L] as? ByteArray ?: throw Invalid("no x coordinate")
                val y = cose[-3L] as? ByteArray ?: throw Invalid("no y coordinate")
                if (x.size != 32 || y.size != 32) throw Invalid("bad P-256 point")
                val params = AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }
                    .getParameterSpec(ECParameterSpec::class.java)
                KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(BigInteger(1, x), BigInteger(1, y)), params))
            }
            kty == 3 && alg == RS256 -> {
                val n = cose[-1L] as? ByteArray ?: throw Invalid("no RSA modulus")
                val e = cose[-2L] as? ByteArray ?: throw Invalid("no RSA exponent")
                if (n.size < 256) throw Invalid("RSA keys must be 2048 bits or more")
                KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(BigInteger(1, n), BigInteger(1, e)))
            }
            else -> throw Invalid("unsupported key type or algorithm")
        }
        return key.encoded to alg
    }

    private fun publicKey(der: ByteArray, alg: Int): PublicKey =
        KeyFactory.getInstance(if (alg == ES256) "EC" else "RSA").generatePublic(X509EncodedKeySpec(der))

    // --- the two ceremonies -------------------------------------------------------------------

    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)

    /** The browser's clientDataJSON: its type, this challenge and this origin, or [Invalid]. */
    private fun clientData(raw: ByteArray, type: String, challenge: ByteArray, origin: String) {
        val o = try { JSONObject(String(raw, Charsets.UTF_8)) } catch (_: Exception) { throw Invalid("unreadable client data") }
        if (o.optString("type") != type) throw Invalid("wrong ceremony")
        if (!MessageDigest.isEqual(unb64(o.optString("challenge")), challenge)) throw Invalid("stale or foreign challenge")
        if (o.optString("origin") != origin) throw Invalid("signed for another site")
        if (o.optBoolean("crossOrigin", false)) throw Invalid("made inside another site's frame")
    }

    private class AuthData(val rpIdHash: ByteArray, val flags: Int, val signCount: Long, val credentialId: ByteArray?, val cose: Map<*, *>?)

    private fun authData(b: ByteArray): AuthData {
        if (b.size < 37) throw Invalid("authenticator data too short")
        val flags = b[32].toInt() and 0xFF
        val count = ((b[33].toLong() and 0xFF) shl 24) or ((b[34].toLong() and 0xFF) shl 16) or ((b[35].toLong() and 0xFF) shl 8) or (b[36].toLong() and 0xFF)
        if (flags and FLAG_AT == 0) return AuthData(b.copyOfRange(0, 32), flags, count, null, null)
        if (b.size < 55) throw Invalid("attested credential data too short")
        val idLen = ((b[53].toInt() and 0xFF) shl 8) or (b[54].toInt() and 0xFF)
        if (idLen !in 16..1023 || b.size < 55 + idLen) throw Invalid("bad credential id")
        val id = b.copyOfRange(55, 55 + idLen)
        val cbor = Cbor(b.copyOfRange(55 + idLen, b.size))
        val cose = cbor.read() as? Map<*, *> ?: throw Invalid("no public key")
        return AuthData(b.copyOfRange(0, 32), flags, count, id, cose)
    }

    private fun checkAuthData(a: AuthData, rpId: String) {
        if (!MessageDigest.isEqual(a.rpIdHash, sha256(rpId.toByteArray()))) throw Invalid("made for another site")
        if (a.flags and FLAG_UP == 0) throw Invalid("nobody was present")
        // Fingerprint, face or the device's screen lock: "user verified" is what makes a passkey a second factor.
        if (a.flags and FLAG_UV == 0) throw Invalid("the device didn't check who you are (fingerprint, face or screen lock)")
    }

    /** A new passkey from navigator.credentials.create(), or [Invalid]. */
    fun register(clientDataJSON: ByteArray, attestationObject: ByteArray, challenge: ByteArray, origin: String, rpId: String): Credential {
        clientData(clientDataJSON, "webauthn.create", challenge, origin)
        val att = Cbor(attestationObject).read() as? Map<*, *> ?: throw Invalid("unreadable attestation")
        val auth = authData(att["authData"] as? ByteArray ?: throw Invalid("no authenticator data"))
        checkAuthData(auth, rpId)
        val id = auth.credentialId ?: throw Invalid("no new credential")
        val (der, alg) = coseKey(auth.cose ?: throw Invalid("no public key"))
        return Credential(id, der, alg, auth.signCount)
    }

    /**
     * The new signature counter after a navigator.credentials.get() signed by [cred], or [Invalid].
     * A counter that doesn't go up (when either side uses one) means a copied key: refused.
     */
    fun login(cred: Credential, clientDataJSON: ByteArray, authenticatorData: ByteArray, signature: ByteArray,
              challenge: ByteArray, origin: String, rpId: String): Long {
        clientData(clientDataJSON, "webauthn.get", challenge, origin)
        val auth = authData(authenticatorData)
        checkAuthData(auth, rpId)
        val sig = Signature.getInstance(if (cred.alg == ES256) "SHA256withECDSA" else "SHA256withRSA")
        sig.initVerify(publicKey(cred.publicKey, cred.alg))
        sig.update(authenticatorData)
        sig.update(sha256(clientDataJSON))
        val ok = try { sig.verify(signature) } catch (_: Exception) { false }
        if (!ok) throw Invalid("bad signature")
        if ((auth.signCount != 0L || cred.signCount != 0L) && auth.signCount <= cred.signCount) throw Invalid("signature counter went backwards: the key may have been copied")
        return auth.signCount
    }

    // --- what is stored -----------------------------------------------------------------------

    /** One saved passkey: the credential, the site it belongs to, a name, and when it was made and used. */
    data class Saved(val cred: Credential, val rpId: String, val name: String, val created: Long, val lastUsed: Long) {
        val idText get() = b64(cred.id)
        fun json(): JSONObject = JSONObject().put("id", idText).put("key", b64(cred.publicKey)).put("alg", cred.alg)
            .put("count", cred.signCount).put("rpId", rpId).put("name", name).put("created", created).put("lastUsed", lastUsed)

        companion object {
            fun parse(o: JSONObject): Saved? = runCatching {
                Saved(Credential(unb64(o.getString("id")), unb64(o.getString("key")), o.getInt("alg"), o.optLong("count")),
                    o.getString("rpId"), o.optString("name"), o.optLong("created"), o.optLong("lastUsed"))
            }.getOrNull()
        }
    }

    fun parseAll(s: String?): List<Saved> = runCatching {
        val a = org.json.JSONArray(s ?: "[]")
        (0 until a.length()).mapNotNull { Saved.parse(a.getJSONObject(it)) }
    }.getOrDefault(emptyList())

    fun json(list: List<Saved>): String = org.json.JSONArray(list.map { it.json() }).toString()

    /** A name for a new passkey: printable, short, or a default. */
    fun cleanName(s: String?): String = s.orEmpty().filter { !it.isISOControl() }.trim().take(40).ifEmpty { "Passkey" }

    // --- for tests and the mock: building what an authenticator sends ---------------------------

    /** A minimal CBOR encoder for the shapes above (tests build authenticator responses with it). */
    fun cbor(v: Any?): ByteArray {
        val out = ByteArrayOutputStream()
        fun head(major: Int, n: Long) {
            when {
                n < 24 -> out.write((major shl 5) or n.toInt())
                n < 0x100 -> { out.write((major shl 5) or 24); out.write(n.toInt()) }
                n < 0x10000 -> { out.write((major shl 5) or 25); out.write((n shr 8).toInt()); out.write(n.toInt() and 0xFF) }
                else -> { out.write((major shl 5) or 26); for (s in 24 downTo 0 step 8) out.write(((n shr s) and 0xFF).toInt()) }
            }
        }
        fun write(x: Any?) {
            when (x) {
                null -> out.write(0xF6)
                is Boolean -> out.write(if (x) 0xF5 else 0xF4)
                is Int -> write(x.toLong())
                is Long -> if (x >= 0) head(0, x) else head(1, -1 - x)
                is ByteArray -> { head(2, x.size.toLong()); out.write(x) }
                is String -> { val b = x.toByteArray(); head(3, b.size.toLong()); out.write(b) }
                is List<*> -> { head(4, x.size.toLong()); x.forEach(::write) }
                is Map<*, *> -> { head(5, x.size.toLong()); x.forEach { (k, value) -> write(k); write(value) } }
                else -> throw IllegalArgumentException("can't encode ${x::class}")
            }
        }
        write(v)
        return out.toByteArray()
    }
}
