package app.kbbridge

import app.kbbridge.keyboard.Layout
import app.kbbridge.protocol.DeviceStatus
import app.kbbridge.protocol.Event
import app.kbbridge.protocol.Proto
import app.kbbridge.scan.AfterCode
import app.kbbridge.scan.Code39FullAscii
import app.kbbridge.scan.ScanConfig
import app.kbbridge.scan.ScanFormat
import app.kbbridge.send.Packer
import app.kbbridge.send.Sender
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Base64
import java.util.zip.GZIPInputStream

class CoreTest {
    private val layouts = Layout.parseAll(File("src/main/assets/layouts.json").readText())
    private fun layout(id: String) = layouts.first { it.id == id }

    @Test fun allLayoutsTypePrintableAscii() {
        val ascii = (32..126).joinToString("") { it.toChar().toString() } + "\n\t"
        for (l in layouts) {
            val enc = l.encode(ascii)
            assertTrue("${l.id} missing ${enc.missing}", enc.missing.isEmpty())
        }
    }

    @Test fun frenchDigitsNeedShift() {
        val k = layout("fr").encode("1").units.single().single()
        assertEquals(Event.Key(0x02, 0x1E), k)
    }

    @Test fun packedScriptRoundTrips() {
        val script = "Get-Process | Where-Object { \$_.CPU -gt 10 }\n\"é à ü\" | Out-Host\n"
        val packed = Packer.pack(script)
        val b64 = Regex("\\+='([A-Za-z0-9+/=]+)'").findAll(packed).joinToString("") { it.groupValues[1] }
        val back = GZIPInputStream(Base64.getDecoder().decode(b64).inputStream()).readBytes().toString(Charsets.UTF_8)
        assertEquals(script, back)
        for (l in layouts) assertTrue(l.id, l.encode(packed).missing.isEmpty())
    }

    @Test fun framesFitAndKeepUnitsWhole() {
        val it = layout("it")
        val units = it.encode("~".repeat(50) + "abc").units   // ~ is a 4-key Alt code on Italian
        val frames = Sender.frames(units, 20)                // tiny MTU: 9 keys per frame
        assertTrue(frames.all { it.first.size <= 20 })
        // every frame must end on a unit boundary (an Alt code is never split)
        val boundaries = units.runningFold(0) { acc, u -> acc + u.size }.toSet()
        val ends = frames.runningFold(0) { acc, f -> acc + f.second }
        assertTrue(ends.all { it in boundaries })
        assertEquals(units.sumOf { it.size }, frames.sumOf { it.second })
    }

    @Test fun statusParses() {
        val b = byteArrayOf(0x80.toByte(), 1, 0x13, 0x00, 0x08, 0x00, 0x08, 5, 0, 0, 0)
        val s = DeviceStatus.parse(b)!!
        assertTrue(s.usbConnected && s.typing && s.encrypted)
        assertEquals(2048, s.free)
        assertEquals(5L, s.typed)
        assertEquals(Proto.F_STATUS, b[0].toInt() and 0xFF)
    }

    @Test fun code39FullAsciiPairs() {
        assertEquals("Hello-1!", Code39FullAscii.decode("H+E+L+L+O-1/A"))
        assertEquals("a@[{:", Code39FullAscii.decode("+A%V%K%P/Z"))
        assertEquals("ABC 123", Code39FullAscii.decode("ABC 123"))     // plain Code 39 untouched
        assertEquals("\t", Code39FullAscii.decode("\$I"))               // $I = TAB
    }

    @Test fun scanTextHasPrefixSuffixAndTerminator() {
        val c = ScanConfig(prefix = "[", suffix = "]", after = AfterCode.Tab)
        assertEquals("[ABC]\t", c.textFor("ABC", ScanFormat.Code128))
        assertEquals("ab\n", ScanConfig(code39FullAscii = true).textFor("+A+B", ScanFormat.Code39))
        assertEquals("+A+B\n", ScanConfig(code39FullAscii = true).textFor("+A+B", ScanFormat.Code128))
        assertEquals("AB\n", ScanConfig().textFor("A\u001DB", ScanFormat.Code128))   // GS separator dropped
    }

    @Test fun configFrameCarriesRolloverFlag() {
        assertEquals(listOf(0x04, 1, 0, 1), Proto.config(1, 0, true).map { it.toInt() and 0xFF })
        assertEquals(listOf(0x04, 6, 6, 0), Proto.config(6, 6).map { it.toInt() and 0xFF })
    }

    @Test fun packedLineWorksOnWindowsPowerShell51() {
        val last = Packer.pack("Write-Host hi").trimEnd().lines().last()
        assertTrue(last, last.contains("[IO.Compression.CompressionMode]::Decompress"))
        assertTrue(last, !last.contains("'Decompress'"))
    }
}
