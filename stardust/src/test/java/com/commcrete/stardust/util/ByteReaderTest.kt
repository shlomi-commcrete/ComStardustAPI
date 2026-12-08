package com.commcrete.stardust.util

import org.junit.Assert.assertEquals
import org.junit.Test

class ByteReaderTest {

    private fun field(text: String, width: Int) = text.toByteArray(Charsets.UTF_8).copyOf(width)

    @Test
    fun `a NUL-padded field reads as its text, and the next field still lines up`() {
        val reader = ByteReader(field("BT-100", 14) + field("000309", 14))

        assertEquals("BT-100", reader.utf8(14))
        assertEquals("000309", reader.utf8(14))
        assertEquals(0, reader.remaining)
    }

    @Test
    fun `a field that fills its width reads whole`() {
        assertEquals("ABCDEFGHIJKLMN", ByteReader("ABCDEFGHIJKLMN".toByteArray()).utf8(14))
    }

    @Test
    fun `bytes after the first NUL are not part of the text`() {
        val bytes = byteArrayOf('A'.code.toByte(), 0, 'Z'.code.toByte(), 0)

        assertEquals("A", ByteReader(bytes).utf8(4))
    }
}
