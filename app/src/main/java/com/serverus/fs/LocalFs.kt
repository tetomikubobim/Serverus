package com.serverus.fs

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream

object LocalFs : Vfs {
    private fun entry(f: File): Entry {
        val dir = f.isDirectory
        return Entry(f.name, f.path, dir, if (dir) 0 else f.length(), f.lastModified())
    }

    override fun list(path: String) = (File(path).listFiles() ?: throw Refused("폴더를 열 수 없습니다: $path")).map(::entry)
    override fun stat(path: String) = File(path).takeIf { it.exists() }?.let(::entry)
    override fun read(path: String, offset: Long): InputStream = FileInputStream(path).also { if (offset > 0) it.channel.position(offset) }
    override fun write(path: String, offset: Long): OutputStream {
        if (offset == 0L) return FileOutputStream(path)
        return FileOutputStream(path, true).also { it.channel.truncate(offset) }
    }
    override fun mkdir(path: String) { if (!File(path).mkdirs() && !File(path).isDirectory) throw Refused("폴더를 만들 수 없습니다: $path") }
    override fun deleteFile(path: String) { if (!File(path).delete() && File(path).exists()) throw Refused("지울 수 없습니다: $path") }
    override fun deleteDir(path: String) = deleteFile(path)
    override fun rename(from: String, to: String) { if (!File(from).renameTo(File(to))) throw Refused("이름을 바꿀 수 없습니다: $from") }
    override fun setTime(path: String, time: Long) { if (time > 0) File(path).setLastModified(time) }
}
