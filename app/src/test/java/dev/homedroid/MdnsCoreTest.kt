package dev.homedroid

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class MdnsCoreTest {
    @Test
    fun normalizeHostnameStripsLocalAndInvalidChars() {
        assertEquals("smarthome", MdnsCore.normalizeHostname("SmartHome.local."))
        assertEquals("smart-home1", MdnsCore.normalizeHostname("  --smart_home1.LOCAL  "))
        assertEquals("", MdnsCore.normalizeHostname("   "))
        assertEquals("smarthome.local", MdnsCore.fqdn("smarthome"))
        assertNull(MdnsCore.fqdn(""))
    }

    @Test
    fun matchQueryDetectsStandardAndUnicastQueries() {
        val pkt = buildQuery("SmartHome.local", MdnsCore.TYPE_A, MdnsCore.CLASS_IN or 0x8000, txId = 0x1234)
        val m = MdnsCore.matchQuery(pkt, pkt.size, "smarthome.local")
        assertNotNull(m)
        assertEquals(0x1234, m!!.txId)
        assertTrue(m.unicast)
        assertEquals(MdnsCore.TYPE_A, m.qtype)
    }

    @Test
    fun matchQueryIgnoresOtherNamesAndResponses() {
        val other = buildQuery("printer.local", MdnsCore.TYPE_A, MdnsCore.CLASS_IN)
        assertNull(MdnsCore.matchQuery(other, other.size, "smarthome.local"))

        val resp = MdnsCore.buildAResponse("smarthome.local", byteArrayOf(192.toByte(), 168.toByte(), 0, 250.toByte()))
        assertNull(MdnsCore.matchQuery(resp, resp.size, "smarthome.local"))
    }

    @Test
    fun buildAResponseEncodesRfc6762Packet() {
        val ip = byteArrayOf(192.toByte(), 168.toByte(), 0, 250.toByte())
        val pkt = MdnsCore.buildAResponse("smarthome.local", ip, ttlSeconds = 120, txId = 0, cacheFlush = true)
        // Flags 0x8400 (QR=1, AA=1), ANCOUNT=1
        assertEquals(0x84.toByte(), pkt[2])
        assertEquals(0x00.toByte(), pkt[3])
        assertEquals(0x00.toByte(), pkt[6])
        assertEquals(0x01.toByte(), pkt[7])
        // Trailing 4 bytes are the IPv4 address
        assertArrayEquals(ip, pkt.copyOfRange(pkt.size - 4, pkt.size))

        val uni = MdnsCore.buildAResponse("smarthome.local", ip, ttlSeconds = 120, txId = 0x42, cacheFlush = false)
        assertEquals(0x00.toByte(), uni[0])
        assertEquals(0x42.toByte(), uni[1])
        // CLASS_IN without cache-flush bit (offset = pkt.size - 12 .. -11)
        val clsHi = uni[uni.size - 12].toInt() and 0xFF
        assertFalse((clsHi and 0x80) != 0)
    }

    @Test
    fun matchQueryHandlesAaaaAndBuildsImmediateNoDataResponse() {
        val pkt = buildQuery("smarthome.local", MdnsCore.TYPE_AAAA, MdnsCore.CLASS_IN, txId = 0x5678)
        val m = MdnsCore.matchQuery(pkt, pkt.size, "smarthome.local")
        assertNotNull(m)
        assertEquals(MdnsCore.TYPE_AAAA, m!!.qtype)
        assertEquals(0x5678, m.txId)

        val nodata = MdnsCore.buildNoDataResponse(txId = 0x5678)
        assertEquals(12, nodata.size)
        assertEquals(0x56.toByte(), nodata[0])
        assertEquals(0x78.toByte(), nodata[1])
        assertEquals(0x84.toByte(), nodata[2]) // QR=1, AA=1
        assertEquals(0x00.toByte(), nodata[3]) // NOERROR
        assertEquals(0x00.toByte(), nodata[6])
        assertEquals(0x00.toByte(), nodata[7]) // ANCOUNT=0
    }

    private fun buildQuery(fqdn: String, qtype: Int, qclass: Int, txId: Int = 0): ByteArray {
        val out = ByteArrayOutputStream()
        out.write((txId ushr 8) and 0xFF); out.write(txId and 0xFF)
        out.write(0); out.write(0) // flags = query
        out.write(0); out.write(1) // qdcount = 1
        out.write(0); out.write(0) // ancount
        out.write(0); out.write(0) // nscount
        out.write(0); out.write(0) // arcount
        for (label in fqdn.split('.')) {
            val b = label.toByteArray(Charsets.US_ASCII)
            out.write(b.size); out.write(b)
        }
        out.write(0)
        out.write((qtype ushr 8) and 0xFF); out.write(qtype and 0xFF)
        out.write((qclass ushr 8) and 0xFF); out.write(qclass and 0xFF)
        return out.toByteArray()
    }
}
