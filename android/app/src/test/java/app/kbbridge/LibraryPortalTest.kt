package app.kbbridge

import app.kbbridge.library.EntryKind
import app.kbbridge.library.LibraryEntry
import app.kbbridge.library.LibraryFormat
import app.kbbridge.library.barcodeFormats
import app.kbbridge.library.barcodeMatrix
import app.kbbridge.portal.normalizePortalHost
import app.kbbridge.portal.portalHostFor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryPortalTest {
    @Test
    fun desktopBackupPreservesScriptAndBarcodeFields() {
        val raw = """
            {"schema":1,"entries":[
              {"id":"a","kind":"script","title":"Test","value":"echo țară\n","category":"USB","format":""},
              {"id":"b","kind":"barcode","title":"Part","value":"00042","category":"","format":"Code 128"}
            ]}
        """.trimIndent()
        val entries = LibraryFormat.restore(raw)
        assertEquals(EntryKind.Script, entries.first().kind)
        assertEquals("echo țară\n", entries.first().value)
        assertEquals("00042", entries.last().value)
        assertEquals(entries, LibraryFormat.restore(LibraryFormat.backup(entries)))
    }

    @Test
    fun csvKeepsQuotedFieldsAndLeadingZeros() {
        val entry = LibraryEntry(EntryKind.Barcode, "Part, \"A\"", "00042", "Line 1\nLine 2", "Code 128")
        val restored = LibraryFormat.readBarcodes("\uFEFF" + LibraryFormat.barcodeCsv(listOf(entry))).single()
        assertEquals(entry.dedupKey(), restored.dedupKey())
        val semicolon = LibraryFormat.readBarcodes("title;value\r\nItem;00017\r\n").single()
        assertEquals("00017", semicolon.value)
        assertEquals("Code 128", semicolon.format)
        assertThrows(IllegalArgumentException::class.java) {
            LibraryFormat.readBarcodes("title,value\nItem,\"open")
        }
    }

    @Test
    fun availableBarcodeFormatsGenerateAndRejectInvalidInput() {
        barcodeFormats.forEach { format ->
            val matrix = barcodeMatrix("A-00042", format)
            assertTrue(matrix.width > 0 && matrix.height > 0 && matrix.enclosingRectangle != null)
        }
        assertThrows(IllegalArgumentException::class.java) { barcodeMatrix("lowercase", "Code 39") }
        assertThrows(IllegalArgumentException::class.java) { barcodeMatrix("țară", "Code 128") }
        assertThrows(IllegalArgumentException::class.java) { barcodeMatrix("ABC", "unknown") }
    }

    @Test
    fun portalAcceptsLanHostnamesAndPrivateIpv4Only() {
        assertEquals("kb-bridge.local", portalHostFor("KB Bridge"))
        assertEquals("kb-bridge.local", normalizePortalHost(" http://KB-Bridge.local/ "))
        assertEquals("192.168.4.1", normalizePortalHost("192.168.4.1"))
        listOf("8.8.8.8", "127.0.0.1", "192.168.1.1/page", "esp.example.com").forEach { input ->
            assertThrows(IllegalArgumentException::class.java) { normalizePortalHost(input) }
        }
    }
}
