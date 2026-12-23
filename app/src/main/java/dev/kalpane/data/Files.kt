package dev.kalpane.data

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

fun hash(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

/** Writes to a temp file, fsyncs, then atomically replaces the target. */
fun writeAtomic(file: File, bytes: ByteArray) {
    file.parentFile?.mkdirs()
    val temp = File(file.parentFile, ".${file.name}.writing")
    FileOutputStream(temp).use { out ->
        out.write(bytes)
        out.fd.sync()
    }
    Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
}

private val forbidden = Regex("""[/\\:*?"<>|\p{Cntrl}#\[\]]""")

/** A file-system and Git friendly name that keeps Unicode (including Kannada). */
fun safeName(input: String, fallback: String = "Untitled"): String {
    val cleaned = input.replace(forbidden, " ")
        .replace(Regex("\\s+"), " ")
        .trim()
        .trimStart('.')
        .limit(chars = 80, bytes = 180)
        .trim()
    return cleaned.ifEmpty { fallback }
}

/**
 * Cuts at a whole character. File names may hold 255 bytes, and a Kannada letter takes three: the
 * byte limit leaves room for " (conflict)", ".canvas.damaged-<time>.json" and the temp file's name.
 */
private fun String.limit(chars: Int, bytes: Int): String {
    var end = 0
    var used = 0
    while (end < length) {
        val point = codePointAt(end)
        used += when { point < 0x80 -> 1; point < 0x800 -> 2; point < 0x10000 -> 3; else -> 4 }
        val next = end + Character.charCount(point)
        if (used > bytes || next > chars) break
        end = next
    }
    return substring(0, end)
}

/** Returns [base], or "base 2", "base 3", ... so that [exists] is false. */
fun uniqueName(base: String, exists: (String) -> Boolean): String {
    if (!exists(base)) return base
    var n = 2
    while (exists("$base $n")) n++
    return "$base $n"
}
