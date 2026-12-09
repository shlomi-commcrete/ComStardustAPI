package com.commcrete.stardust.util


import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.core.net.toUri
import com.commcrete.stardust.ble.BleManager
import com.commcrete.stardust.request_objects.RegisterUser
import com.commcrete.stardust.room.new_db.contact.ContactType
import com.commcrete.stardust.room.new_db.contact.FullContactData
import com.commcrete.stardust.room.new_db.message.ContactsFileIntegrity
import com.commcrete.stardust.room.new_db.message.SharedContactSummary
import com.commcrete.stardust.stardust.StardustInitConnectionHandler
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.time.Instant
import java.util.Locale

object ContactsFileParserUtil {

    private const val CSV_NEWLINE = "\r\n"
    private const val UTF8_BOM = "﻿"
    private const val CSV_MIME_TYPE = "text/csv"

    /**
     * The columns of both file kinds, in order. Model/Serial come after the legacy columns, so a
     * positional reader of the old format still sees ID..Image where it expects them.
     * Must match [ContactCsvRow.values].
     */
    private val CONTACT_HEADERS = listOf("ID", "Device_ID", "Name", "Type", "Image", "Model", "Serial")

    private data class ContactCsvRow(
        val id: String,
        val deviceId: String,
        val name: String,
        val type: String,
        val image: String,
        val model: String,
        val serial: String,
    ) {
        /** In [CONTACT_HEADERS] order. */
        fun values(): List<String> = listOf(id, deviceId, name, type, image, model, serial)
    }

    /**
     * Exports contacts to a CSV file matching the legacy TS format:
     *
     * ID,Device_ID,Name,Type,Image,Model,Serial
     * ...rows...
     *
     * #HASH:<base36>
     * #COUNT:<n>
     * #CREATED:<iso-utc>
     * #CREATOR:<creator>
     */
    @Throws(IOException::class)
    fun exportContactsToCsv(
        context: Context,
        contacts: Set<FullContactData>,
        fileName: String = "contacts_export",
        creatorName: String = "Contacts System",
    ): FileUtils.MediaStoreFile {
        val content = buildContactsCsvContent(contacts, creatorName)
        val finalName = ensureExtension(fileName, ".csv")
        return writeToDownloads(context, finalName, CSV_MIME_TYPE) { out ->
            out.bufferedWriter(Charsets.UTF_8).use { writer ->
                writer.write(content)
                writer.flush()
            }
        }
    }

    /** A contacts file written to Downloads: where, under which name, and how many contact rows. */
    data class ExportedContactsFile(
        val uri: Uri,
        /** The name actually written — MediaStore adds " (1)" when the asked-for one is taken. */
        val displayName: String,
        /** Contact rows in the file; a contact with no callsign is left out (see [buildCsvRows]). */
        val rowCount: Int,
    )

    /**
     * The operator-facing export: a protected `.xlsx` workbook in the legacy tool's layout
     * ([ContactsXlsx]), with its check code, plus what a notice needs to tell the operator — the name
     * it got and the rows it holds. Same rows, order and filter as the CSV. On a throw nothing is left
     * in Downloads (see [writeToDownloads]). Blocking IO: call it off the main thread.
     */
    @Throws(IOException::class)
    fun exportContactsToDownloads(
        context: Context,
        contacts: Set<FullContactData>,
        fileName: String,
        creatorName: String = "Contacts System",
    ): ExportedContactsFile {
        val rows = buildCsvRows(contacts)
        val finalName = ensureExtension(fileName, ".xlsx")
        val written = writeToDownloads(context, finalName, ContactsXlsx.MIME_TYPE) { out ->
            out.use { ContactsXlsx.write(it, CONTACT_HEADERS, rows.map(ContactCsvRow::values), creatorName, Instant.now()) }
        }
        return ExportedContactsFile(uri = written.uri, displayName = storedName(context, written.uri) ?: finalName, rowCount = rows.size)
    }

    /**
     * Writes a file to Downloads as [fileName] through [write], which must close the stream. The
     * MediaStore row is created pending — other apps do not list it — and published only once the
     * whole file is written. On any failure, including an interrupt from a caller's deadline, the row
     * (or, before Android 10, the file) is deleted and the exception rethrown: a half-written file must
     * never sit in Downloads looking like an export. The returned stream is already closed.
     */
    @Throws(IOException::class)
    private fun writeToDownloads(
        context: Context,
        fileName: String,
        mimeType: String,
        write: (java.io.OutputStream) -> Unit,
    ): FileUtils.MediaStoreFile {
        val mediaFile = createInDownloads(context, fileName, mimeType)
        var finished = false
        try {
            write(mediaFile.outputStream)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val publish = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                context.contentResolver.update(mediaFile.uri, publish, null, null)
            }
            finished = true
        } finally {
            if (!finished) removePartial(context, mediaFile.uri)
        }
        return mediaFile
    }

    /** Best effort: the caller is already failing with the write's own exception. */
    private fun removePartial(context: Context, uri: Uri) {
        try {
            if (uri.scheme == "file") uri.path?.let { File(it).delete() }
            else context.contentResolver.delete(uri, null, null)
        } catch (e: Exception) {
            // A pending row left behind is not listed by other apps, and MediaStore expires it.
            StardustLog.w(LogType.FILES, "ContactsFileParserUtil", "Partial contacts file not removed: ${e.javaClass.simpleName}")
        }
    }

    /** The name MediaStore gave [uri], or null when it cannot be read back (then the asked-for name is the label). */
    private fun storedName(context: Context, uri: Uri): String? {
        if (uri.scheme == "file") return uri.lastPathSegment
        return try {
            context.contentResolver.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (e: SecurityException) {
            StardustLog.w(LogType.FILES, "ContactsFileParserUtil", "Contacts file name not read back: ${e.javaClass.simpleName}")
            null
        }
    }

    /**
     * Exports [contacts] to CSV and returns a local [File] in the app cache, ready to
     * be sent as a chat attachment. Encapsulates the export + the MediaStore→File copy
     * a sharing caller would otherwise do inline.
     */
    @Throws(IOException::class)
    fun createContactsShareFile(
        context: Context,
        contacts: Set<FullContactData>,
        fileName: String,
    ): File {
        val mediaFile = exportContactsToCsv(context = context, contacts = contacts, fileName = fileName)
        val shareFile = File(context.cacheDir, "contact_share.csv")
        context.contentResolver.openInputStream(mediaFile.uri).use { input ->
            shareFile.outputStream().use { output -> input?.copyTo(output) }
        }
        return shareFile
    }

    /** Pure builder for tests/callers that only need the CSV payload. */
    fun buildContactsCsvContent(
        contacts: Set<FullContactData>,
        creatorName: String = "Contacts System",
    ): String = buildCsvContent(buildCsvRows(contacts), creatorName)

    /** The data rows, as written: a contact with no callsign is left out; sorted by callsign, then ids. */
    private fun buildCsvRows(contacts: Set<FullContactData>): List<ContactCsvRow> =
        contacts
            .map(::mapContactToCsvRow)
            .filter { it.name.isNotBlank() }
            .sortedWith(
                compareBy<ContactCsvRow> { it.name.lowercase(Locale.getDefault()) }
                    .thenBy { it.id.lowercase(Locale.getDefault()) }
                    .thenBy { it.deviceId.lowercase(Locale.getDefault()) }
            )

    private fun buildCsvContent(rows: List<ContactCsvRow>, creatorName: String): String {
        val csvDataContent = buildCsvDataContent(rows)
        val dataHash = generateCsvHash(csvDataContent)
        val timestamp = Instant.now().toString()

        val metadata = listOf(
            "",
            "#HASH:$dataHash",
            "#COUNT:${rows.size}",
            "#CREATED:$timestamp",
            "#CREATOR:$creatorName",
        )

        return UTF8_BOM + csvDataContent + CSV_NEWLINE + metadata.joinToString(CSV_NEWLINE)
    }

    private fun mapContactToCsvRow(contact: FullContactData): ContactCsvRow {
        val entity = contact.contact
        val image = normalizeImageName(entity.image.orEmpty())
        return when (contact) {
            is FullContactData.User -> {
                val device = contact.devices.firstOrNull()
                ContactCsvRow(
                    id = contact.userId,
                    deviceId = device?.id.orEmpty(),
                    name = entity.name,
                    type = "app",
                    image = image,
                    model = device?.model.orEmpty(),
                    serial = device?.serial.orEmpty(),
                )
            }
            is FullContactData.Group -> ContactCsvRow(
                id = contact.groupId,
                deviceId = "",
                name = entity.name,
                type = "group",
                image = image,
                model = "",
                serial = "",
            )
            is FullContactData.Device -> ContactCsvRow(
                id = "",
                deviceId = contact.deviceId,
                name = entity.name,
                type = "device",
                image = image,
                model = contact.deviceData.model.orEmpty(),
                serial = contact.deviceData.serial.orEmpty(),
            )
        }
    }

    private fun buildCsvDataContent(rows: List<ContactCsvRow>): String {
        val textFields = setOf("ID", "Device_ID", "Serial")

        val body = rows.map { row ->
            row.values().zip(CONTACT_HEADERS).joinToString(",") { (value, header) ->
                encodeCsvValue(value, forceExcelText = textFields.contains(header))
            }
        }
        return listOf(CONTACT_HEADERS.joinToString(","))
            .plus(body)
            .joinToString(CSV_NEWLINE)
    }

    private fun encodeCsvValue(value: String, forceExcelText: Boolean): String {
        if (forceExcelText && value.isNotEmpty()) return "=\"$value\""
        val mustQuote = value.contains(',') || value.contains('"') || value.contains('\n')
        return if (mustQuote) "\"${value.replace("\"", "\"\"")}\"" else value
    }

    /** The CSV check code: [jsStringHash] of the data section with LF line ends, trimmed. */
    private fun generateCsvHash(csvDataContent: String): String =
        jsStringHash(csvDataContent.replace(CSV_NEWLINE, "\n").trim())

    /**
     * The source TS app's string hash, used by both file kinds: `hash = ((hash << 5) - hash) + charCode`
     * in 32 bits over UTF-16 units, then `Math.abs(hash).toString(36)`.
     */
    internal fun jsStringHash(text: String): String {
        var hash = 0
        text.forEach { ch ->
            hash = (hash shl 5) - hash + ch.code
        }
        val positive = kotlin.math.abs(hash.toLong())
        return positive.toString(36)
    }

    private fun normalizeImageName(raw: String): String {
        val known = setOf(
            "User", "Group", "Device", "Vehicle", "Helicopter",
            "Aircraft", "Marine_Vessel", "Tank", "HQ",
        )
        if (known.contains(raw)) return raw

        return when (raw.trim().lowercase(Locale.getDefault())) {
            "user" -> "User"
            "group", "people" -> "Group"
            "device" -> "Device"
            "vehicle" -> "Vehicle"
            "helicopter" -> "Helicopter"
            "aircraft" -> "Aircraft"
            "marine_vessel", "marine vessel", "vessel" -> "Marine_Vessel"
            "tank" -> "Tank"
            "hq" -> "HQ"
            else -> "User"
        }
    }

    private fun ensureExtension(fileName: String, extension: String): String =
        if (fileName.lowercase(Locale.ROOT).endsWith(extension)) fileName else "$fileName$extension"

    @Throws(IOException::class)
    private fun createInDownloads(context: Context, fileName: String, mimeType: String): FileUtils.MediaStoreFile {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            createInMediaStore(context, fileName, mimeType)
        } else {
            createLegacy(fileName)
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    @Throws(IOException::class)
    private fun createInMediaStore(context: Context, fileName: String, mimeType: String): FileUtils.MediaStoreFile {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, mimeType)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            // Hidden until whole; writeToDownloads publishes it (or deletes it on failure).
            put(MediaStore.Downloads.IS_PENDING, 1)
        }

        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Failed to create contacts file in Downloads")
        val out = try {
            resolver.openOutputStream(uri, "w")
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        } ?: run {
            resolver.delete(uri, null, null)
            throw IOException("Failed to open contacts file output stream")
        }
        return FileUtils.MediaStoreFile(uri, out)
    }

    @Throws(IOException::class)
    private fun createLegacy(fileName: String): FileUtils.MediaStoreFile {
        val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!downloadsDir.exists()) downloadsDir.mkdirs()
        val file = File(downloadsDir, fileName)
        return FileUtils.MediaStoreFile(uri = file.toUri(), outputStream = FileOutputStream(file))
    }

    suspend fun saveContactsToDatabase(rawData: List<FolderReader.ExcelUser>) {
        val contacts = parseContactsForDb(rawData)
        DataManager.getAppRepo().insertContactsWithChats(contacts)
    }

    fun registerSelectedUser(selectedUser: FolderReader.ExcelUser): Boolean {

        if(selectedUser.id.isEmpty()) { return false }

        val newUser = RegisterUser(
            displayName = selectedUser.name,
            _deviceId = selectedUser.deviceId,
            _appId = selectedUser.id
        ).apply {
            // The file row's device is the one the operator is linked to ("" when the row has none).
            linkedDeviceId = selectedUser.deviceId
        }
        SharedPreferencesUtil.setAppUser(newUser)

        return true

    }

    /**
     * Parses a contacts CSV (the format produced by [exportContactsToCsv]) back into
     * a list of [FullContactData].
     *
     * The header row, trailing metadata lines (`#HASH`, `#COUNT`, ...) and blank lines
     * are ignored. Excel text-guarded values (`="0000032b"`) and quoted values are
     * decoded before mapping.
     */
    fun parseContactsFromCsv(csvContent: String): List<FullContactData> {
        val excelUsers = parseCsvToExcelUsers(csvContent)
        return parseContactsForDb(excelUsers)
    }

    /**
     * Reads a contacts CSV [file] from disk and parses it into a list of [FullContactData].
     * Returns an empty list if the file cannot be read.
     */
    fun parseContactsFromCsv(file: File): List<FullContactData> {
        val content = try {
            file.readText(Charsets.UTF_8)
        } catch (e: IOException) {
            return emptyList()
        }
        return parseContactsFromCsv(content)
    }

    /**
     * Reads a contacts CSV from a content [uri] (e.g. a file picked by the user) and parses it
     * into a list of [FullContactData]. Returns an empty list if the stream cannot be read.
     */
    fun parseContactsFromCsv(uri: Uri): List<FullContactData> {
        val content = try {
            DataManager.appContext.contentResolver.openInputStream(uri)?.use { input ->
                input.readBytes().toString(Charsets.UTF_8)
            }
        } catch (e: IOException) {
            null
        } ?: return emptyList()
        return parseContactsFromCsv(content)
    }

    /**
     * Parses a contacts CSV into a compact [SharedContactSummary] for caching in a
     * message's [com.commcrete.stardust.room.new_db.message.FileSummary]. This is the
     * single parse: the message bubble then renders from the summary without touching
     * the file again. Blank-named rows are dropped, matching [buildContactsCsvContent].
     */
    fun buildSharedContactSummary(file: File): SharedContactSummary {
        val content = try {
            file.readText(Charsets.UTF_8)
        } catch (e: IOException) {
            // Nothing readable: no contacts, and nothing that could be verified either.
            return SharedContactSummary(totalCount = 0, contacts = emptyList(), integrity = ContactsFileIntegrity.NO_CHECK_CODE)
        }
        return buildSharedContactSummary(content)
    }

    /** The summary carries the file's check-code result, so the app can refuse it before importing anything. */
    fun buildSharedContactSummary(csvContent: String): SharedContactSummary {
        val contacts = parseContactsFromCsv(csvContent)
        return SharedContactSummary(totalCount = contacts.size, contacts = contacts, integrity = checkContactsCsv(csvContent))
    }

    /**
     * Checks a contacts file's bytes against the check code written into it: a workbook by its
     * document-properties code ([ContactsXlsx.check]; an `.xls` has none), anything else as a CSV in
     * any encoding the reader accepts ([checkContactsCsv]). The kind comes from the bytes, as in
     * [FolderReader]'s reader, so a file is checked as what it will be read as.
     */
    fun checkContactsFile(bytes: ByteArray): ContactsFileIntegrity =
        if (ContactsCsv.looksLikeWorkbook(bytes)) ContactsXlsx.check(bytes)
        else checkContactsCsv(ContactsCsv.decode(bytes))

    /**
     * Recomputes the check code over the file's data section — every line before the first `#` metadata
     * line, the way [buildContactsCsvContent] hashed it — and compares it with the stored `#HASH:` value.
     * Any change to a row, its order, the header or the delimiter breaks the match: the file is refused,
     * never repaired.
     */
    fun checkContactsCsv(text: String): ContactsFileIntegrity {
        val lines = text.removePrefix(UTF8_BOM).split("\r\n", "\n", "\r")
        val stored = lines.firstOrNull { it.trim().startsWith("#HASH:") }
            ?.trim()?.removePrefix("#HASH:")?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return ContactsFileIntegrity.NO_CHECK_CODE
        val firstMetadata = lines.indexOfFirst { it.trim().startsWith("#") }
        val data = lines.subList(0, firstMetadata).joinToString("\n")
        return if (generateCsvHash(data).equals(stored, ignoreCase = true)) ContactsFileIntegrity.VALID
        else ContactsFileIntegrity.MISMATCH
    }

    /**
     * The rows of a contacts CSV a person made — saved from a spreadsheet program, so in whatever
     * encoding and with whatever delimiter that program used (see [ContactsCsv]) — as the same rows
     * the Excel reader returns, so login and "Load contacts" take either file the same way.
     *
     * Applies the Excel reader's own rules: values are trimmed, and a device row that carries only a
     * Device ID is returned with it as its id. A row with neither id is left out, as there. The caller
     * says the file is unreadable when nothing comes back.
     */
    fun parseUsersFromCsvBytes(bytes: ByteArray): List<FolderReader.ExcelUser> {
        val text = ContactsCsv.decode(bytes)
        val header = text.removePrefix(UTF8_BOM).split("\r\n", "\n", "\r").firstOrNull { it.isNotBlank() && !it.startsWith("#") }
            ?: return emptyList()
        val delimiter = ContactsCsv.detectDelimiter(header)
        return parseCsvToExcelUsers(text, delimiter).mapNotNull { user ->
            user.name = user.name.trim()
            user.type = user.type.trim()
            user.image = user.image.trim()
            user.model = user.model.trim()
            user.serial = user.serial.trim()
            when {
                user.id.isNotEmpty() -> user
                user.deviceId.isNotEmpty() -> user.also {
                    it.id = it.deviceId
                    it.deviceId = ""
                }
                else -> null
            }
        }
    }

    private fun parseCsvToExcelUsers(csvContent: String, delimiter: Char = ','): List<FolderReader.ExcelUser> {
        val lines = csvContent
            .removePrefix(UTF8_BOM)
            .split("\r\n", "\n", "\r")

        val headerIndex = lines.indexOfFirst { it.isNotBlank() && !it.startsWith("#") }
        if (headerIndex == -1) return emptyList()

        val headerMap = splitCsvLine(lines[headerIndex], delimiter)
            .mapIndexed { index, header -> decodeCsvField(header).trim().lowercase(Locale.getDefault()) to index }
            .toMap()

        fun List<String>.value(key: String): String {
            // Same alias table the Excel reader uses, so both paths accept the
            // same header spellings ("device id", "img", ...).
            val index = FolderReader.HEADER_ALIASES[key]?.firstNotNullOfOrNull { headerMap[it] }
                ?: headerMap[key]
                ?: return ""
            return decodeCsvField(getOrElse(index) { "" })
        }

        val users = mutableListOf<FolderReader.ExcelUser>()
        for (i in (headerIndex + 1) until lines.size) {
            val line = lines[i]
            if (line.isBlank() || line.startsWith("#")) continue

            val fields = splitCsvLine(line, delimiter)
            val user = FolderReader.ExcelUser(
                _id = fields.value("id"),
                _deviceId = fields.value("device_id"),
                name = fields.value("name"),
                type = fields.value("type"),
                image = fields.value("image"),
                model = fields.value("model"),
                serial = fields.value("serial"),
            )
            users.add(user)
        }
        return users
    }

    /**
     * Splits a single CSV line into raw fields on [delimiter], honoring double-quoted sections and `""`
     * escapes. The delimiter is a comma for our own files; a spreadsheet program may use another.
     */
    private fun splitCsvLine(line: String, delimiter: Char = ','): List<String> {
        val fields = mutableListOf<String>()
        val current = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                inQuotes -> when {
                    c == '"' && i + 1 < line.length && line[i + 1] == '"' -> {
                        current.append('"')
                        i++
                    }
                    c == '"' -> inQuotes = false
                    else -> current.append(c)
                }
                c == '"' -> inQuotes = true
                c == delimiter -> {
                    fields.add(current.toString())
                    current.setLength(0)
                }
                else -> current.append(c)
            }
            i++
        }
        fields.add(current.toString())
        return fields
    }

    /** Strips the leading `=` used by the Excel text guard (`="..."`) left over after quote handling. */
    private fun decodeCsvField(field: String): String = field.removePrefix("=")

    /** Why [parseContactsForDb] left a row out. */
    enum class RejectReason {
        /** Its type is not app, group or device — blank included. */
        UNKNOWN_TYPE,
        /** Its type is known, but it carries no id that kind of contact needs. */
        NOT_A_CONTACT,
    }

    /**
     * @param onRejected told of every row left out and why, so the operator can be shown it.
     *   Null keeps the old callers (files from our own exporter) unchanged.
     */
    fun parseContactsForDb(
        contacts: List<FolderReader.ExcelUser>,
        onRejected: ((FolderReader.ExcelUser, RejectReason) -> Unit)? = null,
    ): List<FullContactData> {
        val result = mutableListOf<FullContactData>()

        for (contact in contacts) {
            val appId = contact.id
            val deviceId = contact.deviceId
            val name = contact.name
            val image = contact.image
            // Blank cells must land as NULL, not "", or the device row records an
            // empty model/serial that reads as "present but empty" downstream.
            val model = contact.model.trim().takeIf { it.isNotEmpty() }
            val serial = contact.serial.trim().takeIf { it.isNotEmpty() }

            // Only the three types the exporter writes. Anything else used to become a DEVICE
            // with the App ID taken as its Device ID — a typo made a radio out of a person.
            val type = when(contact.type.trim().lowercase()) {
                "app" -> ContactType.USER
                "group" -> ContactType.GROUP
                "device" -> ContactType.DEVICE
                else -> {
                    onRejected?.invoke(contact, RejectReason.UNKNOWN_TYPE)
                    continue
                }
            }

            val fullContact = when (type) {
                ContactType.USER -> FullContactData.Companion.createUserContact(
                    name = name,
                    image = image,
                    userId = appId,
                    deviceId = deviceId,
                    model = model,
                    serial = serial,
                )
                ContactType.GROUP -> FullContactData.Companion.createGroupContact(
                    name = name,
                    image = image,
                    groupId = appId,
                )
                ContactType.DEVICE -> FullContactData.Companion.createDeviceContact(
                    name = name,
                    image = image,
                    // FolderReader moves a device row's device_id into `id` when the
                    // ID column is empty, so fall back to it — otherwise the row is
                    // rejected for a blank device id and the contact is dropped.
                    deviceId = deviceId.ifEmpty { appId },
                    model = model,
                    serial = serial,
                )
            }

            if (fullContact != null) result.add(fullContact)
            else onRejected?.invoke(contact, RejectReason.NOT_A_CONTACT)
        }
        return result.sortedBy { it.contact.name }
    }


    private fun onFinishLoadData() {
        if(!BleManager.isBluetoothConnected() && !BleManager.isUSBConnected) { return }
        StardustInitConnectionHandler.start()
    }

}