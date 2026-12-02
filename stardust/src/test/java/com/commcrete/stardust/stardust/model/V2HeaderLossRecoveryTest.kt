package com.commcrete.stardust.stardust.model

import com.commcrete.stardust.stardust.StardustPackageUtils
import com.commcrete.stardust.util.ReedSolomon
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * A V2 transfer whose first header is lost is still buildable: the header is RS slot 0 and a copy
 * of it follows slot 3, 9, 27, … The receiver therefore holds V2 data that arrives with no
 * transfer open ([StardustFileStartParserV2.isDataPacket]) until a copy comes. Built the way
 * FileSender.createSparePackagesV2 / sendPackageV2 build the wire packets.
 */
class V2HeaderLossRecoveryTest {

    private val parser = StardustFileStartParserV2()

    private fun packageOf(data: Array<Int>) = StardustPackage(
        syncBytes = arrayOf(),
        destinationBytes = arrayOf(),
        sourceBytes = arrayOf(),
        stardustControlByte = StardustControlByte(),
        stardustOpCode = StardustPackageUtils.StardustOpCode.SEND_FILE,
        length = data.size,
        data = data,
    )

    private class Sent(val header: ByteArray, val codeword: List<ByteArray>, val k: Int, val p: Int)

    /** Header + [chunks] data chunks of 58 bytes, [parity] parity: N = 1 + chunks + parity. */
    private fun send(chunks: Int, parity: Int): Sent {
        val rnd = Random(chunks * 31 + parity)
        val header = rnd.nextBytes(58)
        val data = listOf(header) + List(chunks) { rnd.nextBytes(58) }
        val codeword = ReedSolomon(totalDataPackets = data.size, totalParityPackets = parity).encode(data)
        return Sent(header, codeword, data.size, parity)
    }

    private fun dataWire(rsIndex: Int, meta: Int, payload: ByteArray): Array<Int> =
        arrayOf(62, (rsIndex shr 8) and 0xFF, rsIndex and 0xFF, (meta shr 8) and 0xFF, meta and 0xFF) +
            payload.map { it.toInt() and 0xFF }.toTypedArray()

    private fun Sent.decodable(received: Set<Int>): Boolean =
        ReedSolomon(totalDataPackets = k, totalParityPackets = p)
            .canRecover((0 until codeword.size).filterNot { it in received }.toSet())

    /**
     * The reported case: a small contact, 4 chunks + 2 parity = 7 slots, 5 needed. First header
     * lost; copy 1 follows slot 3.
     */
    @Test
    fun `first header lost — header copy plus held slots 1 to 3 decodes`() {
        val sent = send(chunks = 4, parity = 2)
        val all = (0 until 7).toSet()
        assertTrue(sent.decodable(all))
    }

    /** Regression: slots before the copy were dropped, leaving the copy and slots 4–6. */
    @Test
    fun `first header lost — without the held slots it cannot decode`() {
        val sent = send(chunks = 4, parity = 2)
        assertFalse(sent.decodable(setOf(0, 4, 5, 6)))
    }

    @Test
    fun `the decoded slot 0 is the header the copy carries`() {
        val sent = send(chunks = 4, parity = 2)
        val received = sent.codeword.mapIndexed { i, s -> if (i == 2) null else s }
        val decoded = ReedSolomon(totalDataPackets = sent.k, totalParityPackets = sent.p).decode(received)
        assertArrayEquals(sent.header, decoded[0])
    }

    @Test
    fun `a V2 data packet is recognised and parses back`() {
        val sent = send(chunks = 4, parity = 2)
        val wire = packageOf(dataWire(rsIndex = 1, meta = 7, payload = sent.codeword[1]))
        assertTrue(parser.isDataPacket(wire))
        val dp = parser.parseDataPacket(wire)
        assertNotNull(dp)
        dp!!
        assertEquals(1, dp.rsIndex)
        assertEquals(7, dp.meta)
        assertArrayEquals(sent.codeword[1], dp.payload)
    }

    /** The rebuilt slot 0 is read by parseHeaderVector; a header packet by parseHeader. Same fields. */
    @Test
    fun `parseHeaderVector reads what parseHeader reads`() {
        val hv = ByteArray(58)
        hv[0] = ((1 shl 5) or 2).toByte()  // PigN, CONTACT
        hv[1] = 17
        "csv".toByteArray().copyInto(hv, 2)
        "contacts".toByteArray().copyInto(hv, 7)
        hv[55] = 0x0A; hv[56] = 0x0B; hv[57] = 0x0C
        val wire = arrayOf(62, 0x53, 0x54, 0x31) + hv.map { it.toInt() and 0xFF }.toTypedArray() + arrayOf(2)
        val fromPacket = parser.parseHeader(packageOf(wire))!!
        val fromVector = parser.parseHeaderVector(hv, copyLevel = 2)
        assertEquals(1, fromVector.encodingWireBits)
        assertEquals(2, fromVector.contentTypeBits)
        assertEquals(17, fromVector.padding)
        assertEquals("csv", fromVector.fileExtension)
        assertEquals("contacts", fromVector.fileName)
        assertEquals(0x0A0B0C, fromVector.originalSize)
        assertEquals(fromPacket.copy(headerVector = hv), fromVector.copy(headerVector = hv))
    }

    @Test
    fun `a header, a short packet and index 0 are not data packets`() {
        val header = arrayOf(62, 0x53, 0x54, 0x31) + Array(59) { 0 }
        assertFalse(parser.isDataPacket(packageOf(header)))
        assertFalse(parser.isDataPacket(packageOf(arrayOf(62, 0, 1) + Array(20) { 0 })))
        assertFalse(parser.isDataPacket(packageOf(dataWire(rsIndex = 0, meta = 7, payload = ByteArray(58)))))
    }
}
