package dev.homedroid

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

class TwoFactorCoreTest {
    // RFC 6238 appendix B: the SHA-1 seed "12345678901234567890"; its 8-digit codes end in these 6 digits.
    private val rfc = "12345678901234567890".toByteArray()

    @Test fun matchesTheRfcTestVectors() {
        for ((seconds, want) in listOf(59L to "287082", 1111111109L to "081804", 1111111111L to "050471",
            1234567890L to "005924", 2000000000L to "279037", 20000000000L to "353130")) {
            assertEquals("t=$seconds", want, TwoFactorCore.code(rfc, TwoFactorCore.step(seconds * 1000)))
        }
    }

    @Test fun base32RoundTripsAndToleratesHowAppsShowIt() {
        assertEquals("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", TwoFactorCore.base32(rfc))
        assertArrayEquals(rfc, TwoFactorCore.base32Decode("gezd gnbv-gy3t qojq gezd gnbv gy3t qojq"))
        val random = TwoFactorCore.newSecret()
        assertEquals(20, random.size)
        assertArrayEquals(random, TwoFactorCore.base32Decode(TwoFactorCore.base32(random)))
        assertNull(TwoFactorCore.base32Decode("not base32!"))
        assertNull(TwoFactorCore.base32Decode(""))
    }

    @Test fun acceptsTheCurrentCodeAndItsNeighboursOnce() {
        val now = 1_700_000_000_000L
        val step = TwoFactorCore.step(now)
        fun c(s: Long) = TwoFactorCore.code(rfc, s)
        assertEquals(step, TwoFactorCore.verifyTotp(rfc, c(step), now, -1))
        assertEquals("a clock 30 s behind", step - 1, TwoFactorCore.verifyTotp(rfc, c(step - 1), now, -1))
        assertEquals("a clock 30 s ahead", step + 1, TwoFactorCore.verifyTotp(rfc, c(step + 1), now, -1))
        assertNull("too old", TwoFactorCore.verifyTotp(rfc, c(step - 2), now, -1))
        assertNull("too far ahead", TwoFactorCore.verifyTotp(rfc, c(step + 2), now, -1))
        assertNull("a code that already logged someone in", TwoFactorCore.verifyTotp(rfc, c(step), now, step))
        assertNull("nor an older one after it", TwoFactorCore.verifyTotp(rfc, c(step - 1), now, step))
        val spaced = c(step).let { "${it.take(3)} ${it.drop(3)}" }
        assertEquals("typed with a space", step, TwoFactorCore.verifyTotp(rfc, spaced, now, -1))
        for (bad in listOf("", "12345", "1234567", "abcdef", "12345a")) assertNull(bad, TwoFactorCore.verifyTotp(rfc, bad, now, -1))
    }

    @Test fun theLinkIsWhatAuthenticatorAppsRead() {
        val uri = TwoFactorCore.uri(rfc, "Redmi K20 Pro")
        assertEquals("otpauth://totp/Homedroid:Redmi%20K20%20Pro?secret=GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ&issuer=Homedroid" +
            "&algorithm=SHA1&digits=6&period=30", uri)
    }

    @Test fun recoveryCodesWorkOnceEachAndAreStoredOnlyAsHashes() {
        val codes = TwoFactorCore.newRecoveryCodes(SecureRandom())
        assertEquals(10, codes.size)
        assertEquals("all different", 10, codes.toSet().size)
        assertTrue(codes.all { Regex("[a-z2-7]{5}-[a-z2-7]{5}").matches(it) })
        val hashes = codes.map(TwoFactorCore::recoveryHash)
        assertFalse("no code is kept as itself", hashes.any { h -> codes.any { h.contains(it.replace("-", "")) } })
        val left = TwoFactorCore.useRecovery(hashes, codes[3].uppercase().replace("-", " "))!!
        assertEquals(9, left.size)
        assertNull("used up", TwoFactorCore.useRecovery(left, codes[3]))
        assertNull(TwoFactorCore.useRecovery(hashes, "aaaaa-aaaaa"))
        assertNull("an authenticator code is not a recovery code", TwoFactorCore.useRecovery(hashes, "123456"))
    }

    @Test fun checkTriesTheAuthenticatorThenRecovery() {
        val now = 1_700_000_000_000L
        val codes = TwoFactorCore.newRecoveryCodes()
        val state = TwoFactorCore.State(enabled = true, lastStep = -1, recovery = codes.map(TwoFactorCore::recoveryHash))
        val totp = TwoFactorCore.code(rfc, TwoFactorCore.step(now))
        assertEquals(TwoFactorCore.Match.Totp(TwoFactorCore.step(now)), TwoFactorCore.check(rfc, state, totp, now))
        val r = TwoFactorCore.check(rfc, state, codes[0], now)
        assertTrue(r is TwoFactorCore.Match.Recovery && r.remaining.size == 9)
        val valid = (-1..1).map { TwoFactorCore.code(rfc, TwoFactorCore.step(now) + it) }
        val wrong = (0..9).map { "$it".repeat(6) }.first { it !in valid }
        assertEquals(TwoFactorCore.Match.None, TwoFactorCore.check(rfc, state, wrong, now))
    }

    @Test fun stateSurvivesStorageAndBadDataIsOff() {
        val s = TwoFactorCore.State(true, 56_666_666, listOf("a", "b"))
        assertEquals(s, TwoFactorCore.State.parse(s.json()))
        for (bad in listOf(null, "", "{", "[]")) assertEquals(TwoFactorCore.State(), TwoFactorCore.State.parse(bad))
    }
}
