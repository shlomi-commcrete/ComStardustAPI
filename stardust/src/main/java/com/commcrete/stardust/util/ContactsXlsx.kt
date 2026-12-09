package com.commcrete.stardust.util

import com.commcrete.stardust.room.new_db.message.ContactsFileIntegrity
import org.apache.poi.ss.usermodel.DataFormatter
import org.apache.poi.ss.usermodel.Row
import org.apache.poi.ss.usermodel.Sheet
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import java.io.ByteArrayInputStream
import java.io.OutputStream
import java.time.Instant
import java.util.Date
import java.util.Optional
import javax.xml.namespace.QName

/**
 * The protected contacts workbook (`.xlsx`) of the legacy web tool ("Contacts System", SheetJS) —
 * the layout of Contacts_Commcrete_Protected_2026-12-02.xlsx, which we now also write:
 *
 *  - `Sheet1`: the header row and one text row per contact.
 *  - A hidden, protected `Verification` sheet: creator, date, `Data Hash:`, `Record Count:`.
 *  - The document properties: category `HASH_<code>`, keywords `PROTECTED,CONTACTS,VERIFIED,COUNT_<n>`.
 *
 * The check code is [ContactsFileParserUtil.jsStringHash] of the rows as the tool's `JSON.stringify`
 * wrote them — `[{"ID":"…","Device_ID":"…",…},…]`, keys in header order — not of a CSV text.
 * Values are hashed untrimmed, exactly as stored, so any edit to a cell breaks the match.
 */
internal object ContactsXlsx {

    const val MIME_TYPE = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"

    private const val CONTACTS_SHEET = "Sheet1"
    private const val VERIFICATION_SHEET = "Verification"
    private const val HASH_PROPERTY_PREFIX = "HASH_"
    private const val HASH_LABEL = "Data Hash:"

    /**
     * The legacy tool's sheet-protection value (Excel's 16-bit legacy password hash — it keeps
     * casual edits out, it is no secret). Copied as is so the tool's own password unlocks our sheet too.
     */
    private const val PROTECTION_HASH = "875F"

    /** Renders cells as Excel shows them, the way [FolderReader] reads the rows. */
    private val formatter by lazy { DataFormatter() }

    /**
     * Checks a workbook against the code stored in it. An `.xls`, a workbook that does not open, or
     * one with no stored code cannot be verified ([ContactsFileIntegrity.NO_CHECK_CODE]).
     */
    fun check(bytes: ByteArray): ContactsFileIntegrity {
        val workbook = try {
            XSSFWorkbook(ByteArrayInputStream(bytes))
        } catch (e: Exception) {
            // Not an .xlsx (an .xls, or a damaged zip): nothing to verify, and the refusal says so.
            StardustLog.w(LogType.FILES, "ContactsXlsx", "Contacts workbook not opened: ${e.javaClass.simpleName}")
            return ContactsFileIntegrity.NO_CHECK_CODE
        }
        return workbook.use { wb ->
            val stored = storedHash(wb) ?: return@use ContactsFileIntegrity.NO_CHECK_CODE
            val sheet = wb.getSheet(CONTACTS_SHEET) ?: wb.getSheetAt(0)
            val (headers, rows) = readTable(sheet)
            if (dataHash(headers, rows).equals(stored, ignoreCase = true)) ContactsFileIntegrity.VALID
            else ContactsFileIntegrity.MISMATCH
        }
    }

    /** The document-properties code first (it survives a re-save in Excel), then the Verification sheet's. */
    private fun storedHash(wb: XSSFWorkbook): String? {
        val category = wb.properties?.coreProperties?.category?.trim().orEmpty()
        if (category.startsWith(HASH_PROPERTY_PREFIX)) {
            category.removePrefix(HASH_PROPERTY_PREFIX).trim().takeIf { it.isNotEmpty() }?.let { return it }
        }
        val verification = wb.getSheet(VERIFICATION_SHEET) ?: return null
        return verification.firstNotNullOfOrNull { row ->
            if (text(row, 0).trim() == HASH_LABEL) text(row, 1).trim().takeIf { it.isNotEmpty() } else null
        }
    }

    /** The header (trailing blank columns dropped) and every row that is not wholly blank. */
    private fun readTable(sheet: Sheet): Pair<List<String>, List<List<String>>> {
        val headerRow = sheet.getRow(sheet.firstRowNum) ?: return emptyList<String>() to emptyList()
        val headers = (0 until headerRow.lastCellNum.toInt().coerceAtLeast(0)).map { text(headerRow, it) }
            .dropLastWhile { it.isBlank() }
        val rows = ((sheet.firstRowNum + 1)..sheet.lastRowNum).mapNotNull { index ->
            val row = sheet.getRow(index) ?: return@mapNotNull null
            headers.indices.map { text(row, it) }.takeUnless { values -> values.all { it.isBlank() } }
        }
        return headers to rows
    }

    private fun text(row: Row, column: Int): String =
        row.getCell(column, Row.MissingCellPolicy.RETURN_BLANK_AS_NULL)?.let { formatter.formatCellValue(it) }.orEmpty()

    fun dataHash(headers: List<String>, rows: List<List<String>>): String =
        ContactsFileParserUtil.jsStringHash(rowsAsJson(headers, rows))

    /** `JSON.stringify(rows)` as the tool called it: compact, keys in header order, every value a string. */
    private fun rowsAsJson(headers: List<String>, rows: List<List<String>>): String = buildString {
        append('[')
        rows.forEachIndexed { r, values ->
            if (r > 0) append(',')
            append('{')
            headers.forEachIndexed { c, header ->
                if (c > 0) append(',')
                appendJsonString(header)
                append(':')
                appendJsonString(values.getOrElse(c) { "" })
            }
            append('}')
        }
        append(']')
    }

    /** JSON.stringify's string escaping (ES2019): `"` `\` and control characters; everything else as is. */
    private fun StringBuilder.appendJsonString(value: String) {
        append('"')
        value.forEachIndexed { i, ch ->
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> when {
                    ch < ' ' -> append("\\u%04x".format(ch.code))
                    // A lone surrogate is escaped too; a valid pair is written as is.
                    ch.isHighSurrogate() && !(i + 1 < value.length && value[i + 1].isLowSurrogate()) -> append("\\u%04x".format(ch.code))
                    ch.isLowSurrogate() && !(i > 0 && value[i - 1].isHighSurrogate()) -> append("\\u%04x".format(ch.code))
                    else -> append(ch)
                }
            }
        }
        append('"')
    }

    /**
     * Writes the workbook to [out], every cell text so leading zeros in IDs and serials stay. Blocking:
     * call it off the main thread.
     */
    fun write(out: OutputStream, headers: List<String>, rows: List<List<String>>, creatorName: String, created: Instant) {
        val hash = dataHash(headers, rows)
        XSSFWorkbook().use { wb ->
            val textStyle = wb.createCellStyle().apply { dataFormat = wb.createDataFormat().getFormat("@") }

            val contacts = wb.createSheet(CONTACTS_SHEET)
            (listOf(headers) + rows).forEachIndexed { r, values ->
                val row = contacts.createRow(r)
                values.forEachIndexed { c, value ->
                    row.createCell(c).apply {
                        setCellValue(value)
                        cellStyle = textStyle
                    }
                }
            }
            // Fixed widths: autoSizeColumn needs java.awt fonts, which Android does not have.
            headers.indices.forEach { contacts.setColumnWidth(it, 16 * 256) }

            // The formula texts are plain text in the tool's file too (never evaluated); kept for a person reading it.
            val verification = wb.createSheet(VERIFICATION_SHEET)
            listOf(
                listOf("Verification Information", ""),
                listOf("Created By:", creatorName),
                listOf("Created Date:", created.toString()),
                listOf(HASH_LABEL, hash),
                listOf("Record Count:", rows.size.toString()),
                listOf("", ""),
                listOf("WARNING:", "Do not modify this sheet"),
                listOf("Notice:", "Any changes to the main data will be detected"),
                listOf("", ""),
                listOf("Integrity Check Formula:", "=IF(COUNTA(Sheet1:Sheet1)=${rows.size + 1},\"✓ ORIGINAL\",\"⚠ MODIFIED\")"),
                listOf("File Status:", "=IF(B10=\"✓ ORIGINAL\",\"🟢 File is original\",\"🔴 File has been tampered with\")"),
            ).forEachIndexed { r, values ->
                val row = verification.createRow(r)
                values.forEachIndexed { c, value -> row.createCell(c).setCellValue(value) }
            }
            verification.setColumnWidth(0, 26 * 256)
            verification.setColumnWidth(1, 48 * 256)
            verification.enableLocking()
            verification.lockObjects(true)
            verification.lockScenarios(true)
            verification.lockSelectLockedCells(true)
            // Through the XML: the typed setter is not in poi-ooxml-lite's schema subset.
            val cursor = verification.ctWorksheet.sheetProtection.newCursor()
            try {
                cursor.setAttributeText(QName("password"), PROTECTION_HASH)
            } finally {
                cursor.dispose()
            }
            wb.setSheetHidden(wb.getSheetIndex(verification), true)

            wb.properties.coreProperties.apply {
                setCategory("$HASH_PROPERTY_PREFIX$hash")
                setKeywords("PROTECTED,CONTACTS,VERIFIED,COUNT_${rows.size}")
                setSubjectProperty("Contacts Data - Protected")
                setTitle("Protected Contacts Export")
                // POI's default is "Apache POI".
                setCreator(creatorName)
                setCreated(Optional.of(Date.from(created)))
            }
            wb.write(out)
        }
    }
}
