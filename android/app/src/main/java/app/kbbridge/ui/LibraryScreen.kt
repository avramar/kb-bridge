package app.kbbridge.ui

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kbbridge.library.EntryKind
import app.kbbridge.library.LibraryEntry
import app.kbbridge.library.LibraryFormat
import app.kbbridge.library.barcodeFormats
import app.kbbridge.library.barcodeMatrix
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.text.DateFormat
import java.util.Date

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LibraryScreen(
    vm: MainViewModel,
    modifier: Modifier = Modifier,
    initialEntry: LibraryEntry? = null,
    onTransfer: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val all by vm.library.entries.collectAsStateWithLifecycle()
    val records by vm.library.history.collectAsStateWithLifecycle()
    val sending by vm.sending.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableStateOf(if (initialEntry?.kind == EntryKind.Barcode) "Barcodes" else "Scripts") }
    val kind = if (tab == "Scripts") EntryKind.Script else EntryKind.Barcode
    var query by rememberSaveable { mutableStateOf("") }
    var menu by remember { mutableStateOf(false) }
    var editing by remember(initialEntry) { mutableStateOf(initialEntry) }
    var deleting by remember { mutableStateOf<LibraryEntry?>(null) }
    var feedback by rememberSaveable { mutableStateOf("") }
    var importType by rememberSaveable { mutableStateOf("script") }
    var pendingFile by remember { mutableStateOf<ByteArray?>(null) }

    val importFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val type = importType
            scope.launch {
                val result = runCatching {
                    val entries = withContext(Dispatchers.IO) {
                        val contents = context.contentResolver.openInputStream(uri)?.use { stream ->
                            val bytes = ByteArrayOutputStream()
                            val block = ByteArray(4096)
                            while (true) {
                                val count = stream.read(block)
                                if (count < 0) break
                                bytes.write(block, 0, count)
                                require(bytes.size() <= 8 * 1024 * 1024) { "File exceeds 8 MB." }
                            }
                            val data = bytes.toByteArray()
                            if (data.size > 1 && ((data[0] == 0xff.toByte() && data[1] == 0xfe.toByte()) ||
                                    (data[0] == 0xfe.toByte() && data[1] == 0xff.toByte())))
                                data.toString(Charsets.UTF_16)
                            else data.toString(Charsets.UTF_8).removePrefix("\uFEFF")
                        } ?: error("Unable to read the selected file.")
                        when (type) {
                            "json" -> LibraryFormat.restore(contents)
                            "csv" -> LibraryFormat.readBarcodes(contents)
                            else -> {
                                val filename = context.contentResolver.query(
                                    uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null,
                                )?.use { if (it.moveToFirst()) it.getString(0) else null }
                                listOf(LibraryEntry(EntryKind.Script, filename.orEmpty().substringBeforeLast('.')
                                    .ifBlank { "Imported script" }.take(160), contents).validated())
                            }
                        }
                    }
                    vm.library.merge(entries)
                }
                feedback = result.fold(onSuccess = { "Imported $it new entries." },
                    onFailure = { it.message ?: "Import failed." })
            }
        }
    }

    fun saveTo(uri: android.net.Uri?) {
        val bytes = pendingFile
        pendingFile = null
        if (uri == null || bytes == null) return
        scope.launch {
            feedback = runCatching {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(bytes) }
                        ?: error("Unable to write the selected file.")
                }
                "File saved."
            }.getOrElse { it.message ?: "Export failed." }
        }
    }

    val jsonFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json"), ::saveTo)
    val csvFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv"), ::saveTo)
    val pngFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/png"), ::saveTo)

    Column(modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text("Library", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
            Column {
                OutlinedButton(onClick = { menu = true }) { Text("Import / export") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    listOf("Import script" to "script", "Import barcode CSV" to "csv", "Import JSON backup" to "json").forEach { (label, type) ->
                        DropdownMenuItem(text = { Text(label) }, onClick = {
                            menu = false
                            importType = type
                            importFile.launch(arrayOf("*/*"))
                        })
                    }
                    DropdownMenuItem(text = { Text("Export JSON backup") }, onClick = {
                        menu = false
                        pendingFile = LibraryFormat.backup(all).toByteArray()
                        jsonFile.launch("kb-bridge-backup.json")
                    })
                    DropdownMenuItem(text = { Text("Export barcode CSV") }, onClick = {
                        menu = false
                        pendingFile = LibraryFormat.barcodeCsv(all).toByteArray()
                        csvFile.launch("kb-bridge-barcodes.csv")
                    })
                }
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("Scripts", "Barcodes", "Activity").forEach { item ->
                FilterChip(selected = tab == item, onClick = { tab = item; query = "" }, label = { Text(item) })
            }
        }
        if (feedback.isNotBlank()) Text(feedback, style = MaterialTheme.typography.bodySmall)
        if (tab == "Activity") {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (records.isEmpty()) item { Text("No transfers yet.") }
                items(records) { record ->
                    OutlinedCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp)) {
                            Text(record.label, style = MaterialTheme.typography.titleMedium)
                            Text("${record.state} · ${record.typed} events · ${DateFormat.getDateTimeInstance().format(Date(record.time))}",
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                OutlinedTextField(query, { query = it }, Modifier.weight(1f), singleLine = true,
                    label = { Text("Search") })
                Button(onClick = { editing = LibraryEntry(kind, format = if (kind == EntryKind.Barcode) "Code 128" else "") }) {
                    Text("New")
                }
            }
            val entries = all.filter { entry ->
                entry.kind == kind && listOf(entry.title, entry.category, entry.value).any { it.contains(query, true) }
            }
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (entries.isEmpty()) item { Text(if (query.isBlank()) "No saved entries." else "No matches.") }
                items(entries, key = { it.id }) { entry ->
                    OutlinedCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                            Text(entry.title, style = MaterialTheme.typography.titleMedium)
                            val meta = listOf(entry.category, entry.format).filter { it.isNotBlank() }
                            if (meta.isNotEmpty()) Text(meta.joinToString(" · "), style = MaterialTheme.typography.labelMedium)
                            Text(entry.value, fontFamily = FontFamily.Monospace, maxLines = 2,
                                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                TextButton(onClick = { editing = entry }) { Text("Edit") }
                                TextButton(enabled = !sending,
                                    onClick = { vm.loadLibraryEntry(entry); onTransfer() }) { Text("Load in Transfer") }
                            }
                        }
                    }
                }
            }
        }
    }

    editing?.let { entry ->
        EntryEditor(entry, onDismiss = { editing = null }, canDelete = all.any { it.id == entry.id },
            onDelete = { deleting = entry; editing = null },
            onSave = { updated -> vm.library.save(updated); editing = null; feedback = "Entry saved." },
            onPng = { bitmap ->
                scope.launch {
                    pendingFile = withContext(Dispatchers.IO) {
                        ByteArrayOutputStream().use { buffer ->
                            bitmap.compress(Bitmap.CompressFormat.PNG, 100, buffer)
                            buffer.toByteArray()
                        }
                    }
                    pngFile.launch("kb-bridge-barcode.png")
                }
            })
    }
    deleting?.let { entry ->
        AlertDialog(onDismissRequest = { deleting = null }, title = { Text("Delete entry?") },
            text = { Text(entry.title) },
            confirmButton = { TextButton(onClick = { vm.library.remove(entry.id); deleting = null }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EntryEditor(
    entry: LibraryEntry,
    onDismiss: () -> Unit,
    canDelete: Boolean,
    onDelete: () -> Unit,
    onSave: (LibraryEntry) -> Unit,
    onPng: (Bitmap) -> Unit,
) {
    var title by rememberSaveable(entry.id) { mutableStateOf(entry.title) }
    var value by rememberSaveable(entry.id) { mutableStateOf(entry.value) }
    var category by rememberSaveable(entry.id) { mutableStateOf(entry.category) }
    var format by rememberSaveable(entry.id) { mutableStateOf(entry.format) }
    var error by remember { mutableStateOf("") }
    var preview by remember { mutableStateOf<Bitmap?>(null) }
    fun change() { preview = null; error = "" }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (entry.kind == EntryKind.Script) "Script" else "Barcode") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(title, { title = it.take(160) }, label = { Text("Title") }, singleLine = true)
                OutlinedTextField(category, { category = it.take(120) }, label = { Text("Category") }, singleLine = true)
                if (entry.kind == EntryKind.Barcode) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    barcodeFormats.forEach { item ->
                        FilterChip(format == item, onClick = { format = item; change() }, label = { Text(item) })
                    }
                }
                OutlinedTextField(value, { value = it.take(if (entry.kind == EntryKind.Script) 200_000 else 1000); change() },
                    Modifier.fillMaxWidth(), label = { Text("Content") },
                    minLines = if (entry.kind == EntryKind.Script) 4 else 1, maxLines = 8)
                if (entry.kind == EntryKind.Barcode) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(onClick = {
                            runCatching { bitmap(value, format) }.onSuccess { preview = it; error = "" }
                                .onFailure { error = it.message ?: "Invalid barcode." }
                        }) { Text("Preview") }
                        preview?.let { image -> TextButton(onClick = { onPng(image) }) { Text("Export PNG") } }
                    }
                    preview?.let { image ->
                        Image(image.asImageBitmap(), "Barcode preview", Modifier.fillMaxWidth().heightIn(max = 220.dp))
                    }
                }
                if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
                if (canDelete) TextButton(onClick = onDelete) { Text("Delete entry") }
            }
        },
        confirmButton = { TextButton(onClick = {
            runCatching { onSave(entry.copy(title = title.trim(), value = value, category = category.trim(), format = format)) }
                .onFailure { error = it.message ?: "Could not save entry." }
        }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

private fun bitmap(value: String, format: String): Bitmap {
    val matrix = barcodeMatrix(value, format)
    val pixels = IntArray(matrix.width * matrix.height) { index ->
        if (matrix[index % matrix.width, index / matrix.width]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
    }
    return Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
}
