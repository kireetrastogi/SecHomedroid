package dev.homedroid

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

class DesktopSigningCoreTest {
    // Made with the JDK's own EC code, and checked by Homedroid Desktop's tests too (desktop/src/signing.rs).
    private val point = "0490a4836efa00e65375f82d8188951880c43f8b4a2d50cf31a6ed8e4c02f3ab2e95d49f1e5ff5acb0fba8b5c87c32e413d959bbc19e5f0bed86e1f0f589ee3d7c"
    private val derSig = "3045022100a2b5901c35a531cbf98215ffee506a17446c719d256b9919c284a5fc30f018670220195d9bad54550daa9fc466474047c2e1479ba1153e980ac9c2816e25cb32fb00"
    private val rawSig = "a2b5901c35a531cbf98215ffee506a17446c719d256b9919c284a5fc30f01867195d9bad54550daa9fc466474047c2e1479ba1153e980ac9c2816e25cb32fb00"
    private val payload = """{"v":1,"phone":"p-1","computer":"c-1","nonce":"00112233445566778899aabbccddeeff","id":"a-1","action":{"kind":"text","text":"hé"}}"""

    /** Verifies a raw r ‖ s signature the way the desktop does, with the JDK. */
    private fun verifies(pointHex: String, sigHex: String, message: String): Boolean {
        val spki = DesktopSigning.hex("3059301306072a8648ce3d020106082a8648ce3d030107034200") + DesktopSigning.hex(pointHex)
        val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spki))
        val raw = DesktopSigning.hex(sigHex)
        fun int(b: ByteArray): ByteArray { val t = b.dropWhile { it == 0.toByte() }.toByteArray(); val v = if (t.isEmpty() || t[0] < 0) byteArrayOf(0) + t else t; return byteArrayOf(2, v.size.toByte()) + v }
        val body = int(raw.copyOfRange(0, 32)) + int(raw.copyOfRange(32, 64))
        val der = byteArrayOf(0x30, body.size.toByte()) + body
        return Signature.getInstance("SHA256withECDSA").run { initVerify(key); update(message.toByteArray(Charsets.UTF_8)); verify(der) }
    }

    @Test fun theSharedVectorAgreesWithTheDesktop() {
        assertEquals("KFYQ-DE4Z-0XCM-W9NG", DesktopSigning.fingerprint(DesktopSigning.hex(point)))
        assertEquals(rawSig, DesktopSigning.hex(DesktopSigning.raw(DesktopSigning.hex(derSig))))
        assertTrue(verifies(point, rawSig, payload))
        assertFalse(verifies(point, rawSig, payload.replace("hé", "he")))
    }

    @Test fun aNewKeySignsActionsTheDesktopCanCheck() {
        val pair = DesktopSigning.newKeyPair()
        val signer = DesktopSigning.Signer(pair.private, pair.public)
        assertEquals(65, signer.point.size)
        assertEquals(130, signer.publicHex.length)
        assertTrue(Regex("([0-9A-HJKMNP-TV-Z]{4}-){3}[0-9A-HJKMNP-TV-Z]{4}").matches(signer.fingerprint))
        val action = JSONObject().put("kind", "launch").put("path", "calc.exe")
        val wire = DesktopSigning.wire(signer, "p-9", "c-7", "0123456789abcdef0123456789abcdef", "a-42", action)
        assertEquals("action", wire.getString("type"))
        assertEquals("a-42", wire.getString("id"))
        val signed = JSONObject(wire.getString("signed"))
        assertEquals(1, signed.getInt("v"))
        assertEquals(listOf("p-9", "c-7", "0123456789abcdef0123456789abcdef", "a-42"),
            listOf("phone", "computer", "nonce", "id").map(signed::getString))
        assertEquals("calc.exe", signed.getJSONObject("action").getString("path"))
        assertFalse("the action travels only inside the signed text", wire.has("action"))
        assertTrue(verifies(signer.publicHex, wire.getString("sig"), wire.getString("signed")))
        val other = DesktopSigning.Signer(DesktopSigning.newKeyPair().private, DesktopSigning.newKeyPair().public)
        assertFalse("another key's signature fails", verifies(signer.publicHex, other.sign(wire.getString("signed").toByteArray()), wire.getString("signed")))
    }

    @Test fun malformedInputIsRefused() {
        assertThrows(IllegalArgumentException::class.java) { DesktopSigning.point(ByteArray(91)) }
        assertThrows(IllegalArgumentException::class.java) { DesktopSigning.raw(byteArrayOf(0x31, 0)) }
        assertTrue(DesktopSigning.validNonce("0123456789abcdef0123456789abcdef"))
        for (bad in listOf(null, "", "0123456789ABCDEF0123456789ABCDEF", "0123", "0123456789abcdef0123456789abcdef0")) assertFalse("$bad", DesktopSigning.validNonce(bad))
    }
}
