package com.localskydive.agent.sandbox

import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Paths
import java.util.zip.GZIPInputStream

/**
 * Thinking Brain v3 — Level 3 (5.2): فكّ `.tar.gz` نقي بـ Kotlin (بلا تبعيات أندرويد/مكتبات خارجية).
 *
 * يُستخدم لفكّ Alpine minirootfs ARM64 داخل `filesDir/sandbox/rootfs/` على الجهاز.
 * حمايات أمنية إلزامية (zip-slip / tar-slip):
 *  - رفض أي اسم مطلق (`/...`) أو يحتوي مقطع `..` → [UnsafeTarEntryException].
 *  - أي وجهة يخرج مسارها canonical عن مجلد الوجهة (بما فيه عبر رابط رمزي سابق) → رفض.
 *  - لا يُتبع أي رابط رمزي عند إنشاء المجلدات (`ensureSafeParents`).
 *  - حد أقصى للمدخلات [MAX_ENTRIES] لتفادي قوس ذاكرة/وقت.
 */
object SandboxTarExtractor {

    class UnsafeTarEntryException(message: String) : IOException(message)

    data class ExtractReport(
        val files: Int = 0,
        val dirs: Int = 0,
        val symlinks: Int = 0,
        val hardlinks: Int = 0,
        val skipped: Int = 0,
        val bytesWritten: Long = 0L
    )

    const val MAX_ENTRIES = 60_000
    private const val BLOCK = 512
    private const val MAX_NAME = 4096

    fun extractTarGz(archive: File, destDir: File): ExtractReport {
        val dest = destDir.canonicalFile
        if (!dest.exists()) dest.mkdirs()
        GZIPInputStream(BufferedInputStream(archive.inputStream(), 64 * 1024)).use { gz ->
            return extractStream(gz, dest)
        }
    }

    fun extractStream(input: InputStream, destDir: File): ExtractReport {
        val dest = destDir.canonicalFile
        if (!dest.exists()) dest.mkdirs()
        val destPrefix = dest.path + File.separator

        var files = 0
        var dirs = 0
        var symlinks = 0
        var hardlinks = 0
        var skipped = 0
        var bytes = 0L
        var entries = 0

        var paxPath: String? = null
        var gnuLongName: String? = null

        val header = ByteArray(BLOCK)
        while (true) {
            if (!readFully(input, header)) break
            if (header.all { it == 0.toByte() }) break // نهاية الأرشيف (كتلتا صفر)
            entries++
            if (entries > MAX_ENTRIES) throw UnsafeTarEntryException("أرشيف بعدد مدخلات أكبر من $MAX_ENTRIES")

            val nameRaw = cString(header, 0, 100)
            val mode = parseOctal(header, 100, 8)
            val size = parseOctal(header, 124, 12)
            val mtime = parseOctal(header, 136, 12)
            val typeFlag = header[156].toInt().toChar()
            val linkName = cString(header, 157, 100)
            val magic = cString(header, 257, 6)
            val prefix = if (magic.startsWith("ustar")) cString(header, 345, 155) else ""

            if (size < 0) throw UnsafeTarEntryException("حجم سالب في ترويسة tar")

            // بيانات الموسّعات (pax / GNU):
            if (typeFlag == 'x' || typeFlag == 'X' || typeFlag == 'g') {
                val data = readEntryData(input, size)
                bytes += size
                if (typeFlag != 'g') {
                    val p = parsePax(data)["path"]
                    if (!p.isNullOrBlank()) paxPath = p
                }
                continue
            }
            if (typeFlag == 'L') {
                val data = readEntryData(input, size)
                bytes += size
                gnuLongName = cString(data, 0, data.size)
                continue
            }
            if (typeFlag == 'K') {
                skipFully(input, size)
                continue
            }

            val rawName = (paxPath ?: gnuLongName ?: (if (prefix.isNotEmpty()) "$prefix/$nameRaw" else nameRaw))
                .trimEnd('\u0000')
            paxPath = null
            gnuLongName = null

            // مدخل جذر الأرشيف القياسي في tar ("." أو "./") لا يمثّل مساراً فرعياً — نتجاوزه بأمان
            val normalizedHeaderName = rawName.replace('\\', '/').trim()
            if (typeFlag == '5' && (normalizedHeaderName == "." || normalizedHeaderName == "./")) {
                dirs++
                skipFully(input, size)
                continue
            }

            val rel = safeRelativePath(rawName, dest)
            val target = File(dest, rel)

            when (typeFlag) {
                '5' -> { // مجلد
                    ensureSafeParents(dest, rel)
                    if (Files.isSymbolicLink(target.toPath()) || (target.exists() && !target.isDirectory)) {
                        Files.deleteIfExists(target.toPath())
                    }
                    if (!target.exists()) target.mkdirs()
                    dirs++
                    skipFully(input, size)
                }
                '2' -> { // symlink
                    ensureSafeParents(dest, rel)
                    runCatching { Files.deleteIfExists(target.toPath()) }
                    val ok = runCatching {
                        Files.createSymbolicLink(target.toPath(), Paths.get(linkName))
                    }.isSuccess
                    if (ok) symlinks++ else skipped++
                    skipFully(input, size)
                }
                '1' -> { // hard link
                    ensureSafeParents(dest, rel)
                    val linkRel = runCatching { safeRelativePath(linkName, dest) }.getOrNull()
                    val src = linkRel?.let { File(dest, it) }
                    if (src != null && src.isFile) {
                        runCatching { Files.deleteIfExists(target.toPath()) }
                        val ok = runCatching {
                            Files.createLink(target.toPath(), src.toPath())
                        }.recoverCatching {
                            src.copyTo(target, overwrite = true)
                            true
                        }.isSuccess
                        if (ok) hardlinks++ else skipped++
                    } else skipped++
                    skipFully(input, size)
                }
                '0', '\u0000', '7' -> { // ملف عادي
                    ensureSafeParents(dest, rel)
                    if (!Files.isSymbolicLink(target.toPath()) && target.exists() && target.isDirectory) {
                        skipFully(input, size)
                        skipped++
                        continue
                    }
                    ensureCanonicalInside(dest, destPrefix, target)
                    runCatching { Files.deleteIfExists(target.toPath()) }
                    FileOutputStream(target).use { out ->
                        var remaining = size
                        val buf = ByteArray(64 * 1024)
                        while (remaining > 0) {
                            val want = minOf(remaining, buf.size.toLong()).toInt()
                            val n = input.read(buf, 0, want)
                            if (n <= 0) throw IOException("أرشيف مقطوع أثناء قراءة بيانات الملف $rawName")
                            out.write(buf, 0, n)
                            remaining -= n
                        }
                    }
                    if ((mode and 0b001_001_001) != 0L) target.setExecutable(true, false)
                    if (mtime > 0) runCatching { target.setLastModified(mtime * 1000L) }
                    files++
                    bytes += size
                    skipPadding(input, size)
                }
                else -> { // أنواع أخرى (fifo/device/…): تُتجاوز بأمان
                    skipFully(input, size)
                    skipped++
                }
            }
        }
        return ExtractReport(files, dirs, symlinks, hardlinks, skipped, bytes)
    }

    // ==================== helpers ====================

    /** يحوّل اسم مدخل tar إلى مسار نسبي آمن داخل الوجهة، أو يرمي [UnsafeTarEntryException]. */
    fun safeRelativePath(rawName: String, dest: File): String {
        if (rawName.length > MAX_NAME) throw UnsafeTarEntryException("اسم مدخل طويل جداً")
        val name = rawName.replace('\\', '/').trimEnd('\u0000')
        if (name.isEmpty()) throw UnsafeTarEntryException("اسم مدخل فارغ")
        if (name.startsWith("/")) throw UnsafeTarEntryException("مسار مطلق مرفوض: $rawName")
        val parts = ArrayList<String>()
        for (seg in name.split('/')) {
            when (seg) {
                "", "." -> continue
                ".." -> throw UnsafeTarEntryException("مسار هروب (..) مرفوض: $rawName")
                else -> parts.add(seg)
            }
        }
        if (parts.isEmpty()) throw UnsafeTarEntryException("مسار مدخل غير صالح: $rawName")
        val rel = parts.joinToString(File.separator)
        // تحقق المسار المعجمي + الأب canonical (دون اتباع روابط رمزية داخل rootfs مثل /bin/sh -> /bin/busybox)
        val destCanon = dest.canonicalFile
        val lexical = destCanon.toPath().resolve(rel).normalize()
        if (!lexical.startsWith(destCanon.toPath())) {
            throw UnsafeTarEntryException("مسار يخرج عن الوجهة: $rawName")
        }
        val parentFile = File(destCanon, rel).parentFile
        if (parentFile != null && parentFile.exists()) {
            val parentCanon = parentFile.canonicalFile
            if (parentCanon != destCanon && !parentCanon.path.startsWith(destCanon.path + File.separator)) {
                throw UnsafeTarEntryException("مسار يخرج عن الوجهة: $rawName")
            }
        }
        return rel
    }

    private fun ensureCanonicalInside(dest: File, destPrefix: String, target: File) {
        val canon = target.parentFile!!.canonicalFile
        if (canon != dest && !canon.path.startsWith(destPrefix)) {
            throw UnsafeTarEntryException("وجهة خارج المجلد المسموح: ${target.name}")
        }
    }

    /** ينشئ المجلدات الأب واحداً واحداً ويرفض أي مكوّن رابطاً رمزياً (منع الهروب عبر symlink). */
    private fun ensureSafeParents(dest: File, rel: String) {
        val parts = rel.split(File.separator).filter { it.isNotEmpty() }
        if (parts.size <= 1) return
        var cur = dest
        for (i in 0 until parts.size - 1) {
            val next = File(cur, parts[i])
            if (Files.isSymbolicLink(next.toPath())) {
                throw UnsafeTarEntryException("مكوّن أب رابط رمزي مرفوض: ${parts[i]}")
            }
            if (!next.exists()) next.mkdirs()
            if (!next.isDirectory) throw UnsafeTarEntryException("مكوّن أب ليس مجلداً: ${parts[i]}")
            cur = next
        }
    }

    private fun parsePax(data: ByteArray): Map<String, String> {
        val text = cString(data, 0, data.size)
        val out = HashMap<String, String>()
        for (line in text.split('\n')) {
            val sp = line.indexOf(' ')
            if (sp <= 0 || sp >= line.length - 1) continue
            val kv = line.substring(sp + 1)
            val eq = kv.indexOf('=')
            if (eq > 0) out[kv.substring(0, eq)] = kv.substring(eq + 1)
        }
        return out
    }

    private fun readEntryData(input: InputStream, size: Long): ByteArray {
        if (size > 1024 * 1024) throw UnsafeTarEntryException("ترويسة pax/GNU ضخمة جداً: $size")
        val data = ByteArray(size.toInt())
        if (!readFully(input, data)) throw IOException("أرشيف مقطوع في ترويسة موسّعة")
        skipPadding(input, size)
        return data
    }

    private fun skipPadding(input: InputStream, size: Long) {
        val pad = ((BLOCK - (size % BLOCK)) % BLOCK).toInt()
        if (pad > 0) skipFully(input, pad.toLong())
    }

    private fun skipFully(input: InputStream, count: Long) {
        var remaining = count
        while (remaining > 0) {
            val n = input.skip(remaining)
            if (n <= 0) {
                if (input.read() < 0) return
                remaining -= 1
            } else {
                remaining -= n
            }
        }
    }

    private fun readFully(input: InputStream, buf: ByteArray): Boolean {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) return off > 0 && off == buf.size
            off += n
        }
        return true
    }

    private fun parseOctal(buf: ByteArray, off: Int, len: Int): Long {
        val s = cString(buf, off, len).trim()
        if (s.isEmpty()) return 0L
        return try {
            s.toLong(8)
        } catch (_: NumberFormatException) {
            0L
        }
    }

    private fun cString(buf: ByteArray, off: Int, len: Int): String {
        var end = off
        val limit = minOf(off + len, buf.size)
        while (end < limit && buf[end] != 0.toByte()) end++
        return String(buf, off, end - off, Charsets.ISO_8859_1)
    }
}
