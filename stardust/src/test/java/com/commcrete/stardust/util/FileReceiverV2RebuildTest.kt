package com.commcrete.stardust.util

import com.commcrete.stardust.stardust.StardustPackageUtils
import com.commcrete.stardust.stardust.model.StardustControlByte
import com.commcrete.stardust.stardust.model.StardustPackage
import com.commcrete.stardust.stardust.model.V2DataPacket
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import kotlin.random.Random

/**
 * [FileReceiverV2.rebuildWithoutHeader]: the header and every copy of it lost, the file rebuilt
 * from data and parity alone — the header is RS slot 0. Packets built the way FileSender's V2 path
 * builds them (gzip, 58-byte chunks, header_vector, RS over header + chunks, N/P in meta).
 */
class FileReceiverV2RebuildTest {

    private val receiver = FileReceiverV2(
        stardustPackage = StardustPackage(
            syncBytes = arrayOf(),
            destinationBytes = arrayOf(),
            sourceBytes = arrayOf(),
            stardustControlByte = StardustControlByte(),
            stardustOpCode = StardustPackageUtils.StardustOpCode.SEND_FILE,
            length = 0,
            data = arrayOf(),
        ),
        transferKey = "t",
        startedAtMs = 0L,
        onComplete = {},
    )

    private class Sent(val file: ByteArray, val packets: List<V2DataPacket>, val n: Int, val p: Int)

    /** [rawImage]: encoding 0 on an IMAGE — sent as the file's own bytes, no compression. */
    private fun send(fileSize: Int, parity: Int, originalSize: Int = fileSize, seed: Int = 1, rawImage: Boolean = false): Sent {
        // Text-like content so gzip has something to do; the receiver only needs it to round-trip.
        val file = ByteArray(fileSize) { ('a' + Random(seed + it).nextInt(4)).code.toByte() }
        val payload = if (rawImage) file
            else ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(file) } }.toByteArray()
        val chunks = payload.toList().chunked(58).map { it.toByteArray() }.toMutableList()
        val padding = 58 - chunks.last().size
        chunks[chunks.lastIndex] = chunks.last().copyOf(58)
        val hv = ByteArray(58)
        hv[0] = if (rawImage) 1 else 0  // encoding 0; content type 1 (IMAGE) or 0 (FILE)
        hv[1] = padding.toByte()
        "txt".toByteArray().copyInto(hv, 2)
        "notes".toByteArray().copyInto(hv, 7)
        hv[55] = (originalSize shr 16).toByte(); hv[56] = (originalSize shr 8).toByte(); hv[57] = originalSize.toByte()
        val codeword = ReedSolomon(totalDataPackets = chunks.size + 1, totalParityPackets = parity).encode(listOf(hv) + chunks)
        val n = codeword.size
        val packets = (1 until n).map { i -> V2DataPacket(rsIndex = i, meta = if (i % 2 == 1) n else parity, payload = codeword[i]) }
        return Sent(file, packets, n, parity)
    }

    private fun Sent.without(vararg rsIndex: Int) = packets.filterNot { it.rsIndex in rsIndex }

    @Test
    fun `header and copies lost, every slot after it arrived — the file and its header`() {
        val sent = send(fileSize = 300, parity = 2)
        val rebuilt = assertRebuilt(receiver.rebuildWithoutHeader(sent.packets))
        assertArrayEquals(sent.file, rebuilt.fileBytes)
        assertEquals("notes", rebuilt.header.fileName)
        assertEquals("txt", rebuilt.header.fileExtension)
        assertEquals(sent.n, rebuilt.totalSlots)
        assertEquals(sent.p, rebuilt.parityCount)
    }

    @Test
    fun `header and one more slot lost, within the parity — rebuilt`() {
        val sent = send(fileSize = 300, parity = 2)
        val rebuilt = assertRebuilt(receiver.rebuildWithoutHeader(sent.without(2)))
        assertArrayEquals(sent.file, rebuilt.fileBytes)
    }

    @Test
    fun `losses past the parity — not yet`() {
        val sent = send(fileSize = 300, parity = 2)
        assertNull(receiver.rebuildWithoutHeader(sent.without(2, 3)))
    }

    /** V1 packages that only look like V2: decode to nonsense, so nothing is recorded. */
    @Test
    fun `random payloads with consistent N and P — nothing`() {
        val sent = send(fileSize = 300, parity = 2)
        val rnd = Random(7)
        val noise = sent.packets.map { it.copy(payload = rnd.nextBytes(58)) }
        assertNull(receiver.rebuildWithoutHeader(noise))
    }

    @Test
    fun `decoded size disagrees with the header's original size — nothing`() {
        val sent = send(fileSize = 300, parity = 2, originalSize = 301)
        assertNull(receiver.rebuildWithoutHeader(sent.packets))
    }

    @Test
    fun `raw image, header and copies lost — rebuilt`() {
        val sent = send(fileSize = 200, parity = 2, rawImage = true)
        val rebuilt = assertRebuilt(receiver.rebuildWithoutHeader(sent.packets))
        assertArrayEquals(sent.file, rebuilt.fileBytes)
        assertEquals(1, rebuilt.header.contentTypeBits)
    }

    /**
     * Regression: images were exempt from the size check, and a raw image decompresses from any
     * bytes — the one header shape stray V1 packages could pass with.
     */
    @Test
    fun `raw image whose size disagrees with the header — nothing`() {
        val sent = send(fileSize = 200, parity = 2, originalSize = 199, rawImage = true)
        assertNull(receiver.rebuildWithoutHeader(sent.packets))
    }

    private fun assertRebuilt(r: FileReceiverV2.Rebuilt?): FileReceiverV2.Rebuilt {
        assertNotNull(r)
        return r!!
    }
}
