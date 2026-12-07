package com.commcrete.stardust.util

import com.commcrete.stardust.room.new_db.contact.FullContactData
import com.commcrete.stardust.room.new_db.message.ContactsFileIntegrity
import org.junit.Assert.assertEquals
import org.junit.Test

class ContactsFileIntegrityTest {

    private val contacts = setOf(
        FullContactData.createUserContact(name = "Alpha", image = null, userId = "1a2b3c4d", deviceId = "d1d1d1d1")!!,
        FullContactData.createUserContact(name = "Bravo", image = "HQ", userId = "5e6f7a8b")!!,
    )

    private val written = ContactsFileParserUtil.buildContactsCsvContent(contacts)

    @Test
    fun `a file the SDK wrote passes, as text and as bytes`() {
        assertEquals(ContactsFileIntegrity.VALID, ContactsFileParserUtil.checkContactsCsv(written))
        assertEquals(ContactsFileIntegrity.VALID, ContactsFileParserUtil.checkContactsFile(written.toByteArray(Charsets.UTF_8)))
    }

    @Test
    fun `a file that crossed line-ending conventions still passes`() {
        assertEquals(ContactsFileIntegrity.VALID, ContactsFileParserUtil.checkContactsCsv(written.replace("\r\n", "\n")))
    }

    @Test
    fun `an edited row breaks the match`() {
        assertEquals(ContactsFileIntegrity.MISMATCH, ContactsFileParserUtil.checkContactsCsv(written.replace("Bravo", "Brav0")))
    }

    @Test
    fun `a row added by hand breaks the match`() {
        val added = written.replaceFirst("\r\n", "\r\n9f9f9f9f,,Mallory,app,User,,\r\n")
        assertEquals(ContactsFileIntegrity.MISMATCH, ContactsFileParserUtil.checkContactsCsv(added))
    }

    @Test
    fun `a file with no check code cannot be verified`() {
        val bare = written.lines().filterNot { it.startsWith("#HASH") }.joinToString("\r\n")
        assertEquals(ContactsFileIntegrity.NO_CHECK_CODE, ContactsFileParserUtil.checkContactsCsv(bare))
        assertEquals(ContactsFileIntegrity.NO_CHECK_CODE, ContactsFileParserUtil.checkContactsCsv("ID,Device_ID,Name\r\n1a2b3c4d,,Alpha"))
    }

    @Test
    fun `an excel workbook is no csv and has no check code`() {
        // A .xlsx is a zip: it starts with PK and is not text.
        val zip = byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(64) { it.toByte() }
        assertEquals(ContactsFileIntegrity.NO_CHECK_CODE, ContactsFileParserUtil.checkContactsFile(zip))
    }

    @Test
    fun `the summary of a received file carries its result`() {
        assertEquals(ContactsFileIntegrity.VALID, ContactsFileParserUtil.buildSharedContactSummary(written).integrity)
        assertEquals(ContactsFileIntegrity.MISMATCH, ContactsFileParserUtil.buildSharedContactSummary(written.replace("Alpha", "Alfa")).integrity)
    }
}
