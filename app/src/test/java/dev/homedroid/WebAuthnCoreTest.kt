package dev.homedroid

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec

/** The test plays the phone's authenticator: a real P-256 key, signing what a browser would. */
class WebAuthnCoreTest {
    private val origin = "https://hd.example.com"
    private val rpId = "hd.example.com"
    private val keys: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val credId = ByteArray(32) { (it * 7).toByte() }

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)
    private fun fixed32(n: BigInteger) = n.toByteArray().let { if (it.size > 32) it.copyOfRange(it.size - 32, it.size) else ByteArray(32 - it.size) + it }
    private fun clientData(type: String, challenge: ByteArray, at: String = origin) =
        JSONObject().put("type", type).put("challenge", WebAuthnCore.b64(challenge)).put("origin", at).toString().toByteArray()

    private fun authData(flags: Int, count: Long, site: String = rpId, attested: Boolean = false): ByteArray {
        val head = sha(site.toByteArray()) + byteArrayOf(flags.toByte()) + ByteArray(4) { ((count shr (24 - 8 * it)) and 0xFF).toByte() }
        if (!attested) return head
        val pub = keys.public as ECPublicKey
        val cose = WebAuthnCore.cbor(linkedMapOf(1L to 2L, 3L to -7L, -1L to 1L, -2L to fixed32(pub.w.affineX), -3L to fixed32(pub.w.affineY)))
        return head + ByteArray(16) + byteArrayOf(0, credId.size.toByte()) + credId + cose
    }

    private fun register(challenge: ByteArray, flags: Int = 0x45, data: ByteArray = clientData("webauthn.create", challenge)) =
        WebAuthnCore.register(data, WebAuthnCore.cbor(linkedMapOf("fmt" to "none", "attStmt" to emptyMap<String, Any>(),
            "authData" to authData(flags, 0, attested = true))), challenge, origin, rpId)

    private fun sign(ad: ByteArray, cd: ByteArray): ByteArray = Signature.getInstance("SHA256withECDSA").run {
        initSign(keys.private); update(ad); update(sha(cd)); sign()
    }

    private fun refused(why: String, block: () -> Unit) {
        try { block(); fail("accepted: $why") } catch (_: WebAuthnCore.Invalid) {}
    }

    @Test fun registersAndLogsInWithARealKey() {
        val c1 = ByteArray(32) { 1 }
        val cred = register(c1)
        assertArrayEquals(credId, cred.id)
        assertEquals(WebAuthnCore.ES256, cred.alg)
        assertArrayEquals("the key is kept as X.509", keys.public.encoded, cred.publicKey)

        val c2 = ByteArray(32) { 2 }
        val cd = clientData("webauthn.get", c2)
        val ad = authData(0x05, 1)
        assertEquals(1L, WebAuthnCore.login(cred, cd, ad, sign(ad, cd), c2, origin, rpId))
    }

    @Test fun refusesEverythingThatIsntExactlyThisSiteChallengeAndUser() {
        val cred = register(ByteArray(32) { 1 })
        val c = ByteArray(32) { 3 }
        fun attempt(cd: ByteArray = clientData("webauthn.get", c), ad: ByteArray = authData(0x05, 2), sig: ByteArray? = null, challenge: ByteArray = c) =
            WebAuthnCore.login(cred, cd, ad, sig ?: sign(ad, cd), challenge, origin, rpId)
        refused("an old challenge") { attempt(challenge = ByteArray(32) { 9 }) }
        refused("another site's page") { attempt(cd = clientData("webauthn.get", c, "https://evil.example")) }
        refused("a registration replayed as a login") { attempt(cd = clientData("webauthn.create", c)) }
        refused("signed for another site") { attempt(ad = authData(0x05, 2, site = "evil.example")) }
        refused("nobody present") { attempt(ad = authData(0x04, 2)) }
        refused("no fingerprint, face or screen lock") { attempt(ad = authData(0x01, 2)) }
        refused("a forged signature") { val ad = authData(0x05, 2); attempt(ad = ad, sig = sign(authData(0x05, 3), clientData("webauthn.get", c))) }
        refused("garbage") { attempt(sig = ByteArray(70)) }
        val used = cred.copy(signCount = 5)
        refused("a counter that went back: a copied key") {
            val ad = authData(0x05, 5); val cd = clientData("webauthn.get", c)
            WebAuthnCore.login(used, cd, ad, sign(ad, cd), c, origin, rpId)
        }
        val zero = authData(0x05, 0); val cd0 = clientData("webauthn.get", c)
        assertEquals("authenticators that keep no counter send 0 every time", 0L, WebAuthnCore.login(cred, cd0, zero, sign(zero, cd0), c, origin, rpId))
    }

    @Test fun registrationNeedsTheUserVerifiedOnThisSite() {
        val c = ByteArray(32) { 4 }
        refused("no fingerprint, face or screen lock") { register(c, flags = 0x41) }
        refused("another site") { register(c, data = clientData("webauthn.create", c, "https://evil.example")) }
        refused("a login replayed as a registration") { register(c, data = clientData("webauthn.get", c)) }
        refused("garbage") { WebAuthnCore.register(clientData("webauthn.create", c), byteArrayOf(1, 2, 3), c, origin, rpId) }
    }

    @Test fun aPasskeyBelongsToADomainOverHttpsThatTheRequestIsFor() {
        assertEquals(origin to rpId, WebAuthnCore.site(origin, "hd.example.com"))
        assertEquals("https://phone.home.arpa:8843" to "phone.home.arpa", WebAuthnCore.site("https://phone.home.arpa:8843", "phone.home.arpa:8843"))
        assertNull("plain HTTP", WebAuthnCore.site("http://hd.example.com", "hd.example.com"))
        assertNull("an IP address: browsers refuse passkeys there", WebAuthnCore.site("https://192.168.1.98:8843", "192.168.1.98:8843"))
        assertNull("another site's page", WebAuthnCore.site("https://evil.example", "hd.example.com"))
        assertNull("another port", WebAuthnCore.site("https://hd.example.com:8443", "hd.example.com"))
        assertNull("no origin", WebAuthnCore.site(null, "hd.example.com"))
        assertNull("a single-label name", WebAuthnCore.site("https://phone", "phone"))
    }

    @Test fun savedPasskeysSurviveStorageAndBadDataIsDropped() {
        val cred = register(ByteArray(32) { 1 })
        val saved = WebAuthnCore.Saved(cred, rpId, "Pixel", 1L, 2L)
        val back = WebAuthnCore.parseAll(WebAuthnCore.json(listOf(saved)))
        assertEquals(listOf(saved), back)
        assertEquals(emptyList<WebAuthnCore.Saved>(), WebAuthnCore.parseAll("not json"))
        assertEquals(emptyList<WebAuthnCore.Saved>(), WebAuthnCore.parseAll("[{\"id\":\"x\"}]"))
        assertEquals("Passkey", WebAuthnCore.cleanName("  \u0000 "))
        assertTrue(WebAuthnCore.cleanName("x".repeat(99)).length == 40)
    }

    @Test fun cborReadsWhatAuthenticatorsSendAndRejectsTheRest() {
        val v = WebAuthnCore.Cbor(WebAuthnCore.cbor(linkedMapOf("a" to listOf(1L, -2L, true, null), 3L to byteArrayOf(9)))).read() as Map<*, *>
        assertEquals(listOf(1L, -2L, true, null), v["a"])
        assertArrayEquals(byteArrayOf(9), v[3L] as ByteArray)
        refused("truncated") { WebAuthnCore.Cbor(byteArrayOf(0x42, 1)).read() }
        refused("indefinite length") { WebAuthnCore.Cbor(byteArrayOf(0x5F)).read() }
    }
}
