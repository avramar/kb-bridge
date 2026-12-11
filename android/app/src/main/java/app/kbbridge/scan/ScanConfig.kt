package app.kbbridge.scan

import android.content.SharedPreferences

/** Symbologies the scanner can read. [mlkit] is ML Kit's Barcode.FORMAT_* value. */
enum class ScanFormat(val label: String, val mlkit: Int) {
    Code39("Code 39", 0x0002),
    Code128("Code 128", 0x0001),
    Code93("Code 93", 0x0004),
    Codabar("Codabar", 0x0008),
    Ean13("EAN-13", 0x0020),
    Ean8("EAN-8", 0x0040),
    UpcA("UPC-A", 0x0200),
    UpcE("UPC-E", 0x0400),
    Itf("ITF", 0x0080),
    Qr("QR", 0x0100),
    DataMatrix("Data Matrix", 0x0010),
    Pdf417("PDF417", 0x0800),
    Aztec("Aztec", 0x1000);

    companion object {
        fun fromMlkit(v: Int) = entries.firstOrNull { it.mlkit == v }
    }
}

/** Key sent after each code, like a scanner's "terminator" setting. */
enum class AfterCode(val label: String, val text: String) {
    Enter("Enter", "\n"),
    Tab("Tab", "\t"),
    None("Nothing", ""),
}

/** Button: read one code each time SCAN (or a volume key) is pressed. Continuous: read everything in view. */
enum class Trigger(val label: String) { Button("Button"), Continuous("Continuous") }

data class ScanConfig(
    val trigger: Trigger = Trigger.Button,
    val formats: Set<ScanFormat> = setOf(ScanFormat.Code39, ScanFormat.Code128),
    val code39FullAscii: Boolean = false,
    val after: AfterCode = AfterCode.Enter,
    val prefix: String = "",
    val suffix: String = "",
    /** Ignore the same code again within this many seconds (0 = never ignore). */
    val repeatGuardSec: Int = 2,
    val beep: Boolean = true,
    val vibrate: Boolean = true,
) {
    /** What gets typed for one scanned value. Control characters other than Tab/Enter are dropped. */
    fun textFor(raw: String, format: ScanFormat?): String {
        val v = if (format == ScanFormat.Code39 && code39FullAscii) Code39FullAscii.decode(raw) else raw
        val clean = v.filter { it == '\t' || it == '\n' || it >= ' ' }
        return prefix + clean + suffix + after.text
    }

    fun save(p: SharedPreferences) {
        p.edit()
            .putString("scan.trigger", trigger.name)
            .putString("scan.formats", formats.joinToString(",") { it.name })
            .putBoolean("scan.c39ascii", code39FullAscii)
            .putString("scan.after", after.name)
            .putString("scan.prefix", prefix)
            .putString("scan.suffix", suffix)
            .putInt("scan.repeat", repeatGuardSec)
            .putBoolean("scan.beep", beep)
            .putBoolean("scan.vibrate", vibrate)
            .apply()
    }

    companion object {
        fun load(p: SharedPreferences): ScanConfig {
            val d = ScanConfig()
            val formats = p.getString("scan.formats", null)
                ?.split(',')?.mapNotNull { n -> ScanFormat.entries.firstOrNull { it.name == n } }?.toSet()
                ?.takeIf { it.isNotEmpty() } ?: d.formats
            return ScanConfig(
                trigger = runCatching { Trigger.valueOf(p.getString("scan.trigger", d.trigger.name)!!) }.getOrDefault(d.trigger),
                formats = formats,
                code39FullAscii = p.getBoolean("scan.c39ascii", d.code39FullAscii),
                after = runCatching { AfterCode.valueOf(p.getString("scan.after", d.after.name)!!) }.getOrDefault(d.after),
                prefix = p.getString("scan.prefix", "") ?: "",
                suffix = p.getString("scan.suffix", "") ?: "",
                repeatGuardSec = p.getInt("scan.repeat", d.repeatGuardSec),
                beep = p.getBoolean("scan.beep", d.beep),
                vibrate = p.getBoolean("scan.vibrate", d.vibrate),
            )
        }
    }
}

/**
 * Code 39 "Full ASCII": lower case and symbols are printed as two-character pairs
 * ($A, %K, /A, +A …). Turns those pairs back into the real characters.
 */
object Code39FullAscii {
    fun decode(s: String): String {
        val out = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            val n = s.getOrNull(i + 1)
            val r = if (n != null && n in 'A'..'Z') pair(c, n) else null
            if (r != null) { out.append(r); i += 2 } else { out.append(c); i++ }
        }
        return out.toString()
    }

    private fun pair(c: Char, n: Char): Char? = when (c) {
        '$' -> (n - 'A' + 1).toChar()                         // $A..$Z = 0x01..0x1A
        '+' -> n.lowercaseChar()                              // +A..+Z = a..z
        '/' -> when (n) {                                     // /A../O = ! .. /, /Z = :
            in 'A'..'O' -> (n - 'A' + 0x21).toChar()
            'Z' -> ':'
            else -> null
        }
        '%' -> when (n) {
            in 'A'..'E' -> (n - 'A' + 0x1B).toChar()          // ESC FS GS RS US
            in 'F'..'J' -> (n - 'F' + ';'.code).toChar()      // ; < = > ?
            in 'K'..'O' -> (n - 'K' + '['.code).toChar()      // [ \ ] ^ _
            in 'P'..'T' -> (n - 'P' + '{'.code).toChar()      // { | } ~ DEL
            'U' -> 0.toChar()
            'V' -> '@'
            'W' -> '`'
            else -> 0x7F.toChar()                             // %X..%Z
        }
        else -> null
    }
}
