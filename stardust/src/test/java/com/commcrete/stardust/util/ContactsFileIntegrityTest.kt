package com.commcrete.stardust.util

import com.commcrete.stardust.room.new_db.contact.FullContactData
import com.commcrete.stardust.room.new_db.message.ContactsFileIntegrity
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.time.Instant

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
    fun `a workbook that does not open cannot be verified`() {
        // Starts like a zip (PK) but is none.
        val zip = byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(64) { it.toByte() }
        assertEquals(ContactsFileIntegrity.NO_CHECK_CODE, ContactsFileParserUtil.checkContactsFile(zip))
    }

    private val headers = listOf("ID", "Device_ID", "Name", "Type", "Image", "Model", "Serial")
    private val rows = listOf(
        listOf("0000037E", "0000032A", "Alpha \"A\" אלפא", "app", "User", "BT 100", "000308"),
        listOf("00000002", "", "Group", "group", "Group", "", ""),
    )

    private fun workbook(edit: (XSSFWorkbook) -> Unit = {}): ByteArray {
        val written = ByteArrayOutputStream().also { ContactsXlsx.write(it, headers, rows, "Contacts System", Instant.EPOCH) }.toByteArray()
        return XSSFWorkbook(ByteArrayInputStream(written)).use { wb ->
            edit(wb)
            ByteArrayOutputStream().also { wb.write(it) }.toByteArray()
        }
    }

    @Test
    fun `the legacy tool's hash is JSON of the rows`() {
        // Computed with the tool's JS: JSON.stringify(rows) then ((h << 5) - h) + charCode, abs, base 36.
        assertEquals("14guyv", ContactsXlsx.dataHash(listOf("ID", "Name"), listOf(listOf("00000002", "Group"))))
    }

    @Test
    fun `a workbook the SDK wrote passes`() {
        assertEquals(ContactsFileIntegrity.VALID, ContactsFileParserUtil.checkContactsFile(workbook()))
    }

    @Test
    fun `an edited cell breaks the match`() {
        val edited = workbook { it.getSheet("Sheet1").getRow(1).getCell(2).setCellValue("Alfa") }
        assertEquals(ContactsFileIntegrity.MISMATCH, ContactsFileParserUtil.checkContactsFile(edited))
    }

    @Test
    fun `the Verification sheet's code is used when the property is gone`() {
        val noProperty = workbook { it.properties.coreProperties.setCategory("") }
        assertEquals(ContactsFileIntegrity.VALID, ContactsFileParserUtil.checkContactsFile(noProperty))
    }

    @Test
    fun `missing values stay in their own columns`() {
        val gaps = listOf(
            listOf("", "804c003a", "Device only", "device", "Vehicle", "", ""),   // no App ID
            listOf("00000002", "", "Group", "group", "Group", "", ""),           // no Device ID, no model/serial
            listOf("11000012", "", "No radio", "app", "User", "", "000173"),     // gap before a value
            listOf("", "", "Name only", "", "", "", ""),
        )
        val bytes = ByteArrayOutputStream().also { ContactsXlsx.write(it, headers, gaps, "Contacts System", Instant.EPOCH) }.toByteArray()

        // Every cell is written, blank ones too, so a reader that counts cells instead of
        // reading their addresses still finds each value under its header.
        val sheetXml = java.util.zip.ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            generateSequence { zip.nextEntry }.first { it.name == "xl/worksheets/sheet1.xml" }
            zip.readBytes().toString(Charsets.UTF_8)
        }
        Regex("<row [^>]*>(.*?)</row>").findAll(sheetXml).forEach { row ->
            assertEquals(headers.size, Regex("<c r=\"[A-G]\\d+\"").findAll(row.groupValues[1]).count())
        }

        XSSFWorkbook(ByteArrayInputStream(bytes)).use { wb ->
            val sheet = wb.getSheet("Sheet1")
            gaps.forEachIndexed { r, expected ->
                val row = sheet.getRow(r + 1)
                assertEquals(expected, headers.indices.map { row.getCell(it).stringCellValue })
            }
        }
        assertEquals(ContactsFileIntegrity.VALID, ContactsFileParserUtil.checkContactsFile(bytes))
    }

    @Test
    fun `a workbook with no code cannot be verified`() {
        val bare = workbook {
            it.properties.coreProperties.setCategory("")
            it.removeSheetAt(it.getSheetIndex("Verification"))
        }
        assertEquals(ContactsFileIntegrity.NO_CHECK_CODE, ContactsFileParserUtil.checkContactsFile(bare))
    }

    @Test
    fun `the summary of a received file carries its result`() {
        assertEquals(ContactsFileIntegrity.VALID, ContactsFileParserUtil.buildSharedContactSummary(written).integrity)
        assertEquals(ContactsFileIntegrity.MISMATCH, ContactsFileParserUtil.buildSharedContactSummary(written.replace("Alpha", "Alfa")).integrity)
    }
}
