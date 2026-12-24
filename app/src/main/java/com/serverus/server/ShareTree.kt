package com.serverus.server

import java.io.File

/** SMB 밖의 서버들이 함께 쓰는 가상 뿌리. "/" 아래에 공유 이름이 보이고 그 아래가 실제 폴더다. */
class ShareTree(shares: List<Share>) {
    val shares: List<Share> = SmbConf.uniqueNames(shares)

    class Node(val share: Share?, val file: File?) {
        val isRoot get() = share == null
        val isShare get() = share != null && file!!.path == File(share.path).path
        val writable get() = share != null && !share.readOnly && !isShare
        val exists get() = isRoot || file!!.exists()
        val isDir get() = isRoot || file!!.isDirectory
    }

    /** ".." 은 뿌리 위로 못 올라가고, 심볼릭 링크로 공유 밖을 가리키면 없는 것으로 친다 */
    fun resolve(path: String): Node? {
        val parts = ArrayList<String>()
        for (p in path.split('/')) when (p) {
            "", "." -> {}
            ".." -> parts.removeLastOrNull()
            else -> { if ('\u0000' in p) return null; parts.add(p) }
        }
        if (parts.isEmpty()) return Node(null, null)
        val s = shares.find { it.name.equals(parts[0], true) } ?: return null
        val f = parts.drop(1).fold(File(s.path)) { a, b -> File(a, b) }
        if (!f.canonicalFile.startsWith(File(s.path).canonicalFile)) return null
        if (parts.size > 1 && parts[1] == TRASH) return null
        return Node(s, f)
    }

    fun children(n: Node): List<Pair<String, File>> =
        if (n.isRoot) shares.map { it.name to File(it.path) }
        else n.file!!.listFiles().orEmpty().filter { it.name != TRASH }.map { it.name to it }

    companion object {
        const val TRASH = ".Trash-serverus"

        /** 사설망·Tailscale 주소만 허용 (SmbConf.ALLOW 와 같은 범위) */
        fun allowed(a: java.net.InetAddress): Boolean {
            if (a.isLoopbackAddress || a.isLinkLocalAddress || a.isSiteLocalAddress) return true
            val b = a.address
            if (b.size == 4) return b[0].toInt() == 100 && (b[1].toInt() and 0xC0) == 64
            return (b[0].toInt() and 0xFE) == 0xFC
        }

        fun samePassword(a: String, b: String) = java.security.MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
    }
}
