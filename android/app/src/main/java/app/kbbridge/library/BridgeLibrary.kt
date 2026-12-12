package app.kbbridge.library

import android.content.SharedPreferences
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatWriter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class EntryKind(val wire: String) { Script("script"), Barcode("barcode") }

data class LibraryEntry(
    val kind: EntryKind,
    val title: String = "",
    val value: String = "",
    val category: String = "",
    val format: String = "",
    val id: String = UUID.randomUUID().toString().replace("-", ""),
) {
    fun validated(): LibraryEntry {
        require(title.isNotBlank() && title.length <= 160) { "Enter a title of 1–160 characters." }
        require(category.length <= 120 && value.isNotBlank() && value.length <= 200_000) {
            "Check the category and content length."
        }
        if (kind == EntryKind.Barcode) barcodeMatrix(value, format)
        return this
    }

    fun dedupKey() = listOf(kind.wire, title, value, category, format)
}

internal val barcodeFormats = listOf("Code 128", "Code 39", "QR")

internal fun barcodeMatrix(value: String, format: String) = MultiFormatWriter().encode(
    value.also {
        require(it.isNotBlank() && it.length <= if (format == "QR") 1000 else 80) {
            "Enter a barcode up to 80 characters or a QR code up to 1,000 characters."
        }
        if (format == "Code 39") require(it.all { char -> char in "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789 .-$/+%" }) {
            "Code 39 uses uppercase letters, digits and the characters space . - $ / + %."
        }
        if (format == "Code 128") require(it.all { char -> char in ' '..'~' }) {
            "Code 128 uses printable ASCII."
        }
    },
    when (format) {
        "Code 128" -> BarcodeFormat.CODE_128
        "Code 39" -> BarcodeFormat.CODE_39
        "QR" -> BarcodeFormat.QR_CODE
        else -> throw IllegalArgumentException("Unknown barcode format.")
    },
    if (format == "QR") 320 else 720,
    if (format == "QR") 320 else 200,
    mapOf(EncodeHintType.CHARACTER_SET to "UTF-8"),
)

data class TransferRecord(val time: Long, val label: String, val state: String, val typed: Int)

internal object LibraryFormat {
    fun backup(entries: List<LibraryEntry>): String = JSONObject().put("schema", 1)
        .put("entries", JSONArray(entries.map { e ->
            JSONObject().put("id", e.id).put("kind", e.kind.wire).put("title", e.title)
                .put("value", e.value).put("category", e.category).put("format", e.format)
        })).toString()

    fun restore(text: String): List<LibraryEntry> {
        val root = JSONObject(text.removePrefix("\uFEFF"))
        require(root.optInt("schema") == 1) { "Unknown KB Bridge backup format." }
        val rows = root.getJSONArray("entries")
        require(rows.length() <= 1000) { "The library can hold at most 1,000 entries." }
        return (0 until rows.length()).map { i ->
            val row = rows.getJSONObject(i)
            val kind = EntryKind.entries.firstOrNull { it.wire == row.getString("kind") }
                ?: throw IllegalArgumentException("An entry has an unknown type.")
            LibraryEntry(kind, row.getString("title"), row.getString("value"), row.getString("category"),
                row.getString("format"), row.optString("id").ifBlank { UUID.randomUUID().toString() }).validated()
        }
    }

    fun barcodeCsv(entries: List<LibraryEntry>): String = buildString {
        append("title,value,category,format\r\n")
        entries.filter { it.kind == EntryKind.Barcode }.forEach { e ->
            append(listOf(e.title, e.value, e.category, e.format).joinToString(",") { field ->
                "\"" + field.replace("\"", "\"\"") + "\""
            })
            append("\r\n")
        }
    }

    fun readBarcodes(raw: String): List<LibraryEntry> {
        val text = raw.removePrefix("\uFEFF")
        val header = text.lineSequence().firstOrNull().orEmpty()
        val delimiter = listOf(',', ';', '\t').maxBy { candidate -> header.count { it == candidate } }
        val rows = parseCsv(text, delimiter)
        val names = rows.firstOrNull().orEmpty().map(String::trim)
        require("title" in names && "value" in names) { "CSV needs title and value columns." }
        require(rows.size <= 1001) { "The library can hold at most 1,000 entries." }
        return rows.drop(1).map { row ->
            fun cell(name: String) = row.getOrNull(names.indexOf(name)).orEmpty()
            LibraryEntry(EntryKind.Barcode, cell("title"), cell("value"), cell("category"),
                cell("format").ifBlank { "Code 128" }).validated()
        }
    }

    private fun parseCsv(input: String, separator: Char): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        val row = mutableListOf<String>()
        val field = StringBuilder()
        var quoted = false
        var closedQuote = false
        var i = 0
        fun endField() {
            row += field.toString()
            field.clear()
            closedQuote = false
        }
        fun endRow() {
            endField()
            if (row.any(String::isNotEmpty)) rows += row.toList()
            row.clear()
        }
        while (i < input.length) {
            val ch = input[i++]
            when {
                quoted && ch == '"' && input.getOrNull(i) == '"' -> { field.append('"'); i++ }
                quoted && ch == '"' -> { quoted = false; closedQuote = true }
                quoted -> field.append(ch)
                ch == separator -> endField()
                ch == '\r' || ch == '\n' -> {
                    if (ch == '\r' && input.getOrNull(i) == '\n') i++
                    endRow()
                }
                ch == '"' && field.isEmpty() && !closedQuote -> { quoted = true }
                !closedQuote && ch != '"' -> field.append(ch)
                else -> throw IllegalArgumentException("Invalid quotation in CSV.")
            }
        }
        require(!quoted) { "Unclosed quotation in CSV." }
        if (row.isNotEmpty() || field.isNotEmpty() || closedQuote) endRow()
        return rows
    }
}

class BridgeLibrary(private val prefs: SharedPreferences) {
    private val _entries = MutableStateFlow(runCatching {
        LibraryFormat.restore(prefs.getString("library.v1", null) ?: LibraryFormat.backup(emptyList()))
    }.getOrDefault(emptyList()))
    val entries = _entries.asStateFlow()
    private val _history = MutableStateFlow(runCatching {
        val json = JSONArray(prefs.getString("transfers.v1", "[]"))
        (0 until json.length()).map { index ->
            json.getJSONObject(index).run {
                TransferRecord(getLong("time"), getString("label"), getString("state"), getInt("typed"))
            }
        }
    }.getOrDefault(emptyList()))
    val history = _history.asStateFlow()

    fun save(entry: LibraryEntry) {
        entry.validated()
        saveAll(_entries.value.filter { it.id != entry.id } + entry)
    }

    fun remove(id: String) = saveAll(_entries.value.filterNot { it.id == id })

    fun merge(incoming: List<LibraryEntry>): Int {
        val known = _entries.value.map(LibraryEntry::dedupKey).toMutableSet()
        val additions = incoming.filter { known.add(it.dedupKey()) }.map { it.copy(id = UUID.randomUUID().toString()) }
        saveAll(_entries.value + additions)
        return additions.size
    }

    private fun saveAll(entries: List<LibraryEntry>) {
        require(entries.size <= 1000) { "The library can hold at most 1,000 entries." }
        val sorted = entries.sortedBy { it.title.lowercase() }
        val backup = LibraryFormat.backup(sorted)
        require(backup.toByteArray().size <= 8 * 1024 * 1024) { "The library exceeds 8 MB." }
        prefs.edit().putString("library.v1", backup).apply()
        _entries.value = sorted
    }

    fun record(record: TransferRecord) {
        val all = (listOf(record) + _history.value).take(100)
        prefs.edit().putString("transfers.v1", JSONArray(all.map {
            JSONObject().put("time", it.time).put("label", it.label).put("state", it.state).put("typed", it.typed)
        }).toString()).apply()
        _history.value = all
    }
}
