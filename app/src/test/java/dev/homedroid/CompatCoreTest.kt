package dev.homedroid

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

class CompatCoreTest {
    @Test
    fun base64RoundTripAndParityWithJavaBase64() {
        val samples = listOf(
            byteArrayOf(),
            byteArrayOf(0),
            byteArrayOf(0, 1),
            byteArrayOf(0, 1, 2),
            "Homedroid Legacy Android 7!".toByteArray(Charsets.UTF_8),
            ByteArray(256) { it.toByte() },
        )
        for (raw in samples) {
            val std = Base64.getEncoder().encodeToString(raw)
            val noPad = Base64.getEncoder().withoutPadding().encodeToString(raw)
            assertEquals(std, Base64Compat.encodeToString(raw))
            assertEquals(noPad, Base64Compat.encodeToString(raw, padding = false))
            assertArrayEquals(raw, Base64Compat.decode(std))
            assertArrayEquals(raw, Base64Compat.decode(noPad))
        }
    }

    @Test
    fun base64MimeIgnoresWhitespaceAndLineBreaks() {
        val raw = "Hello Android 7.0 MIME Base64!".toByteArray(Charsets.UTF_8)
        val encoded = Base64Compat.encodeToString(raw)
        val wrapped = encoded.chunked(8).joinToString("\r\n ")
        assertArrayEquals(raw, Base64Compat.decodeMime(wrapped))
    }

    @Test(expected = IllegalArgumentException::class)
    fun base64StrictRejectsIllegalChars() {
        Base64Compat.decode("SGVsbG8=***")
    }

    @Test
    fun pbkdf2MatchesJdkHmacSha256BitForBit() {
        val salt = "0123456789abcdef".toByteArray(Charsets.UTF_8)
        val pin = "482910"
        val expected = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(pin.toCharArray(), salt, 2048, 256)).encoded
        val actual = Pbkdf2Compat.hmacSha256(pin.toCharArray(), salt, 2048, 256)
        assertArrayEquals(expected, actual)
    }

    @Test
    fun legacyProfileGatesHeavyAppsAndSetsGoMemoryLimits() {
        assertTrue(LegacyProfileCore.isLowRam(907))
        assertTrue(LegacyProfileCore.isLowRam(1024))
        assertFalse(LegacyProfileCore.isLowRam(2048))

        assertNotNull(LegacyProfileCore.blockedReason("jellyfin", emptyList(), "arm", lowRam = true))
        assertNotNull(LegacyProfileCore.blockedReason("immich", listOf("arm64", "amd64"), "arm", lowRam = true))
        assertNull(LegacyProfileCore.blockedReason("mosquitto", emptyList(), "arm", lowRam = true))
        assertNull(LegacyProfileCore.blockedReason("aria2", emptyList(), "arm", lowRam = true))

        val caddyEnv = LegacyProfileCore.goMemoryEnv("caddy", lowRam = true)
        assertEquals("25", caddyEnv["GOGC"])
        assertEquals("28MiB", caddyEnv["GOMEMLIMIT"])
        assertTrue(LegacyProfileCore.goMemoryEnv("caddy", lowRam = false).isEmpty())
    }
}
