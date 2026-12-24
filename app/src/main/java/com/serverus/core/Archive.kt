package com.serverus.core

import com.serverus.fs.Paths
import com.serverus.fs.Refused
import net.sf.sevenzipjbinding.ExtractAskMode
import net.sf.sevenzipjbinding.ExtractOperationResult
import net.sf.sevenzipjbinding.IArchiveExtractCallback
import net.sf.sevenzipjbinding.IArchiveOpenCallback
import net.sf.sevenzipjbinding.ICryptoGetTextPassword
import net.sf.sevenzipjbinding.IInArchive
import net.sf.sevenzipjbinding.IOutCreateCallback
import net.sf.sevenzipjbinding.IOutItem7z
import net.sf.sevenzipjbinding.ISequentialInStream
import net.sf.sevenzipjbinding.ISequentialOutStream
import net.sf.sevenzipjbinding.PropID
import net.sf.sevenzipjbinding.SevenZip
import net.sf.sevenzipjbinding.SevenZipException
import net.sf.sevenzipjbinding.impl.OutItemFactory
import net.sf.sevenzipjbinding.impl.RandomAccessFileInStream
import net.sf.sevenzipjbinding.impl.RandomAccessFileOutStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.charset.Charset
import java.util.Date
import java.util.concurrent.CancellationException
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class NeedPassword(wrong: Boolean) : java.io.IOException(if (wrong) "암호가 틀립니다" else "암호가 필요합니다")

object Archive {
    private val EXT = setOf("zip", "7z", "rar", "tar", "gz", "tgz", "bz2", "tbz2", "xz", "txz", "cbz", "cbr", "iso")
    fun isArchive(name: String) = name.substringAfterLast('.', "").lowercase() in EXT
    private fun base(name: String) = name.replace(Regex("(?i)\\.(tar\\.(gz|bz2|xz)|[a-z0-9]{1,4})$"), "").ifEmpty { name }

    /** 압축 안의 이름으로 폴더 밖에 쓰지 못하게 한다 (Zip Slip) */
    fun target(root: File, name: String): File? {
        val parts = name.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty() || parts.any { !Paths.safe(it) }) return null
        val f = parts.fold(root) { a, b -> File(a, b.map { if (it in ":*?\"<>|" || it.code < 32) '_' else it }.joinToString("")) }
        return f.takeIf { it.canonicalFile.startsWith(root.canonicalFile) }
    }

    /** 압축 파일 옆에 같은 이름의 폴더를 만들어 푼다. 다 풀린 뒤에만 보이게 이름을 바꾼다. */
    fun extract(file: File, password: String?, p: Progress): File {
        val tmp = File(file.parentFile, ".${file.name.take(60)}.${System.nanoTime()}.svpart")
        if (!tmp.mkdir()) throw Refused("이 폴더에 쓸 수 없습니다")
        try {
            if (!plainZip(file, tmp, p)) seven(file, tmp, password, p)
            // tar.gz 처럼 두 겹인 것은 안쪽까지 푼다
            tmp.listFiles().orEmpty().singleOrNull()?.takeIf { it.name.endsWith(".tar", true) && !file.name.endsWith(".zip", true) }?.let { seven(it, tmp, null, p); it.delete() }
            val out = File(file.parentFile, Paths.free(base(file.name)) { File(file.parentFile, it).exists() })
            if (!tmp.renameTo(out)) throw Refused("결과를 저장할 수 없습니다")
            return out
        } catch (e: Throwable) { tmp.deleteRecursively(); throw e }
    }

    /** 암호 없는 zip. 옛 윈도우 zip 의 한글 이름(CP949)을 알아본다. 해당 없으면 false. */
    private fun plainZip(file: File, root: File, p: Progress): Boolean {
        if (file.extension.lowercase() !in setOf("zip", "cbz") || encryptedZip(file)) return false
        fun open(c: String) = runCatching { ZipFile(file, Charset.forName(c)).also { z -> z.entries().asSequence().forEach { if ('\uFFFD' in it.name) { z.close(); error("") } } } }.getOrNull()
        val z = open("UTF-8") ?: open("windows-949") ?: return false
        z.use {
            val l = z.entries().toList()
            p.total(l.sumOf { maxOf(0, it.size) }, l.count { !it.isDirectory })
            val b = ByteArray(1 shl 17)
            for (e in l) {
                val f = target(root, e.name) ?: continue
                if (e.isDirectory) { f.mkdirs(); continue }
                f.parentFile!!.mkdirs(); p.file(e.name)
                z.getInputStream(e).use { i -> FileOutputStream(f).use { o -> while (true) { if (p.cancelled) throw CancellationException(); val n = i.read(b); if (n < 0) break; o.write(b, 0, n); p.moved(n.toLong()) } } }
                if (e.time > 0) f.setLastModified(e.time)
                p.fileDone()
            }
        }
        return true
    }

    private fun encryptedZip(f: File): Boolean = RandomAccessFile(f, "r").use { r ->
        val h = ByteArray(8); if (r.read(h) < 8) return false
        h[0] == 0x50.toByte() && h[1] == 0x4B.toByte() && h[2].toInt() == 3 && h[6].toInt() and 1 != 0
    }

    private fun seven(file: File, root: File, password: String?, p: Progress) {
        var asked = false
        RandomAccessFile(file, "r").use { raf ->
            val open = object : IArchiveOpenCallback, ICryptoGetTextPassword {
                override fun setTotal(f: Long?, b: Long?) {}
                override fun setCompleted(f: Long?, b: Long?) {}
                override fun cryptoGetTextPassword(): String { asked = true; return password.orEmpty() }
            }
            val a: IInArchive = try { SevenZip.openInArchive(null, RandomAccessFileInStream(raf), open) }
            catch (e: SevenZipException) { if (asked) throw NeedPassword(password != null); throw Refused("열 수 없는 압축 파일입니다 (손상됐거나 지원하지 않는 형식)") }
            a.use {
                val n = a.numberOfItems
                var total = 0L; var files = 0
                for (i in 0 until n) if (a.getProperty(i, PropID.IS_FOLDER) != true) { total += (a.getProperty(i, PropID.SIZE) as? Long) ?: 0; files++ }
                p.total(total, files)
                var bad: Throwable? = null
                val cb = object : IArchiveExtractCallback, ICryptoGetTextPassword {
                    var out: FileOutputStream? = null; var f: File? = null; var idx = 0
                    override fun cryptoGetTextPassword(): String { asked = true; return password.orEmpty() }
                    override fun setTotal(t: Long) {}
                    override fun setCompleted(c: Long) { if (p.cancelled) throw SevenZipException("cancel") }
                    override fun prepareOperation(m: ExtractAskMode) {}
                    override fun getStream(i: Int, m: ExtractAskMode): ISequentialOutStream? {
                        idx = i; f = null
                        if (m != ExtractAskMode.EXTRACT) return null
                        val name = (a.getProperty(i, PropID.PATH) as? String).orEmpty().ifEmpty { base(file.name) }
                        val t = target(root, name) ?: return null
                        if (a.getProperty(i, PropID.IS_FOLDER) == true) { t.mkdirs(); return null }
                        // 링크는 풀지 않는다 (링크를 거쳐 밖에 쓰는 것을 막음)
                        if ((a.getProperty(i, PropID.SYM_LINK) as? String).orEmpty().isNotEmpty()) return null
                        t.parentFile!!.mkdirs(); p.file(name)
                        val o = FileOutputStream(t); out = o; f = t
                        return ISequentialOutStream { d -> if (p.cancelled) throw SevenZipException("cancel"); try { o.write(d) } catch (e: java.io.IOException) { bad = e; throw SevenZipException(e) }; p.moved(d.size.toLong()); d.size }
                    }
                    override fun setOperationResult(r: ExtractOperationResult) {
                        out?.close(); out = null
                        if (r != ExtractOperationResult.OK && bad == null) bad = if (asked || a.getProperty(idx, PropID.ENCRYPTED) == true) NeedPassword(password != null) else Refused("압축 파일이 손상됐습니다: ${f?.name.orEmpty()}")
                        (a.getProperty(idx, PropID.LAST_MODIFICATION_TIME) as? Date)?.let { f?.setLastModified(it.time) }
                        if (f != null) p.fileDone()
                    }
                }
                try { a.extract(null, false, cb) } catch (e: SevenZipException) {
                    cb.out?.close()
                    if (p.cancelled) throw CancellationException()
                    throw bad ?: if (asked) NeedPassword(password != null) else Refused("압축을 풀 수 없습니다: ${e.message}")
                }
                bad?.let { throw it }
            }
        }
    }

    /** 7z 는 암호를 걸면 AES-256 으로 파일 이름까지 숨긴다. zip 은 암호 없이만 만든다 (옛 zip 암호는 쉽게 풀린다). */
    fun create(items: List<File>, out: File, password: String?, p: Progress) {
        val all = ArrayList<Pair<File, String>>()
        fun walk(f: File, rel: String) { if (p.cancelled) throw CancellationException(); all.add(f to rel); if (f.isDirectory) f.listFiles().orEmpty().sortedBy { it.name }.forEach { walk(it, "$rel/${it.name}") } }
        items.forEach { walk(it, it.name) }
        p.total(all.sumOf { if (it.first.isDirectory) 0 else it.first.length() }, all.count { !it.first.isDirectory })
        val tmp = File(out.parentFile, ".${out.name.take(60)}.${System.nanoTime()}.svpart")
        try {
            if (out.name.endsWith(".7z", true)) make7z(all, tmp, password, p) else makeZip(all, tmp, p)
            if (p.cancelled) throw CancellationException()
            if (out.exists() || !tmp.renameTo(out)) throw Refused("결과를 저장할 수 없습니다")
        } finally { tmp.delete() }
    }

    private fun makeZip(all: List<Pair<File, String>>, out: File, p: Progress) = ZipOutputStream(FileOutputStream(out).buffered(1 shl 18)).use { z ->
        val b = ByteArray(1 shl 17)
        for ((f, rel) in all) {
            // 영상·사진은 더 줄지 않으므로 속도를 택한다
            z.setLevel(if (HttpMedia.packed(f.name)) Deflater.NO_COMPRESSION else Deflater.DEFAULT_COMPRESSION)
            z.putNextEntry(ZipEntry(if (f.isDirectory) "$rel/" else rel).apply { time = f.lastModified() })
            if (!f.isDirectory) { p.file(f.name); f.inputStream().use { i -> while (true) { if (p.cancelled) throw CancellationException(); val n = i.read(b); if (n < 0) break; z.write(b, 0, n); p.moved(n.toLong()) } }; p.fileDone() }
            z.closeEntry()
        }
    }

    private fun make7z(all: List<Pair<File, String>>, out: File, password: String?, p: Progress) {
        var bad: Throwable? = null
        class Cb : IOutCreateCallback<IOutItem7z>, ICryptoGetTextPassword {
            override fun cryptoGetTextPassword() = password
            override fun setTotal(t: Long) {}
            override fun setCompleted(c: Long) { if (p.cancelled) throw SevenZipException("cancel") }
            override fun setOperationResult(ok: Boolean) {}
            override fun getItemInformation(i: Int, fac: OutItemFactory<IOutItem7z>): IOutItem7z = fac.createOutItem().apply {
                val (f, rel) = all[i]
                propertyPath = rel; propertyIsDir = f.isDirectory; dataSize = if (f.isDirectory) 0 else f.length(); propertyLastModificationTime = Date(f.lastModified())
            }
            override fun getStream(i: Int): ISequentialInStream? {
                val f = all[i].first
                if (f.isDirectory) return null
                p.file(f.name)
                val s = f.inputStream()
                return object : ISequentialInStream {
                    override fun read(d: ByteArray): Int {
                        if (p.cancelled) throw SevenZipException("cancel")
                        val n = try { s.read(d) } catch (e: java.io.IOException) { bad = e; throw SevenZipException(e) }
                        if (n <= 0) { p.fileDone(); return 0 }
                        p.moved(n.toLong()); return n
                    }
                    override fun close() = s.close()
                }
            }
        }
        RandomAccessFile(out, "rw").use { raf ->
            SevenZip.openOutArchive7z().use { a ->
                a.setLevel(if (all.all { it.first.isDirectory || HttpMedia.packed(it.first.name) }) 0 else 3)
                a.setThreadCount(Runtime.getRuntime().availableProcessors())
                if (password != null) a.setHeaderEncryption(true)
                try { a.createArchive(RandomAccessFileOutStream(raf), all.size, Cb()) } catch (e: SevenZipException) { if (p.cancelled) throw CancellationException(); throw bad ?: e }
            }
        }
    }
}

object HttpMedia {
    fun packed(name: String) = Archive.isArchive(name) || com.serverus.server.HttpServer.mime(name).let { (it.startsWith("video/") || it.startsWith("audio/") || it.startsWith("image/")) && !name.endsWith(".bmp", true) && !name.endsWith(".wav", true) && !name.endsWith(".svg", true) }
}
