package app.kbbridge.send

import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.GZIPOutputStream

/**
 * "Packed run" mode: compresses a PowerShell script and turns it into a few
 * short lines that rebuild and run it on the target PC.
 *
 *   $k=''
 *   $k+='H4sIAAAA...'        (one line per chunk)
 *   iex(...GZipStream...)    (decompress and run)
 *
 * Why: one Enter per line instead of per script line, 3-5x fewer keystrokes,
 * and only characters that every supported layout can type.
 */
object Packer {
    const val CHUNK = 800
    const val VAR = "\$kbb"

    fun gzipBase64(script: String): String {
        val bos = ByteArrayOutputStream()
        GZIPOutputStream(bos).use { it.write(script.toByteArray(Charsets.UTF_8)) }
        return Base64.getEncoder().encodeToString(bos.toByteArray())
    }

    fun pack(script: String): String {
        val b64 = gzipBase64(script)
        val sb = StringBuilder()
        sb.append("$VAR=''\n")
        b64.chunked(CHUNK).forEach { sb.append("$VAR+='").append(it).append("'\n") }
        sb.append(
            "iex([IO.StreamReader]::new([IO.Compression.GZipStream]::new(" +
                // explicit enum: on Windows PowerShell 5.1 the string 'Decompress' matches both the
                // CompressionMode and the CompressionLevel constructor ("ambiguous overloads")
                "[IO.MemoryStream]::new([Convert]::FromBase64String($VAR))," +
                "[IO.Compression.CompressionMode]::Decompress)).ReadToEnd())" +
                ";Remove-Variable kbb\n"
        )
        return sb.toString()
    }
}
