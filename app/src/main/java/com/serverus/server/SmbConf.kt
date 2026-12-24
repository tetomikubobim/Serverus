package com.serverus.server

/** smb.conf 만들기. 안드로이드에 기대지 않는 순수 함수라 단위 시험이 된다. */
object SmbConf {
    /** 사설망·Tailscale 에서 온 접속만 받는다 (폰의 모바일 데이터로 노출되는 것을 막음) */
    const val ALLOW = "127. 10. 172.16.0.0/12 192.168. 169.254. 100.64.0.0/10 ::1 fe80::/10 fc00::/7"

    fun shareName(raw: String): String =
        raw.map { if (it.code < 32 || it in "\"/\\[]:;|<>+=,*?%") ' ' else it }.joinToString("")
            .trim().take(60).ifEmpty { "share" }

    private val RESERVED = setOf("global", "homes", "printers", "ipc$", "print$")

    /** 이름이 겹치거나 예약어면 번호를 붙인다 */
    fun uniqueNames(shares: List<Share>): List<Share> {
        val used = RESERVED.toMutableSet()
        return shares.map { s ->
            val base = shareName(s.name)
            var n = base
            var i = 2
            while (!used.add(n.lowercase())) n = "$base ${i++}"
            s.copy(name = n)
        }
    }

    fun build(root: String, port: Int, shares: List<Share>): String = buildString {
        val v = "$root/var"
        append(
            """
            [global]
              workgroup = WORKGROUP
              server string = Serverus
              security = user
              server role = standalone server
              map to guest = Never
              restrict anonymous = 2
              hosts allow = $ALLOW
              disable netbios = yes
              smb ports = $port
              server min protocol = SMB2_10
              private dir = $v/private
              lock directory = $v/lock
              state directory = $v/state
              cache directory = $v/cache
              pid directory = $v/run
              ncalrpc dir = $v/ncalrpc
              passdb backend = tdbsam:$v/private/passdb.tdb
              username map = $v/private/users.map
              log file = $v/log.smbd
              max log size = 500
              log level = 1
              load printers = no
              printing = bsd
              printcap name = /dev/null
              disable spoolss = yes
              nt acl support = no
              ea support = no
              store dos attributes = no
              map archive = no
              map hidden = no
              map readonly = no
              map system = no
              unix extensions = no
              kernel oplocks = no
              kernel share modes = no
              posix locking = no
              durable handles = yes
              strict locking = no
              strict sync = no
              use sendfile = yes
              aio read size = 1
              aio write size = 1
              deadtime = 0
              keepalive = 60
              socket options = TCP_NODELAY SO_KEEPALIVE
              veto files = /.Trash-serverus/
              dos charset = CP850
              unix charset = UTF-8
            """.trimIndent()
        )
        append('\n')
        for (s in uniqueNames(shares)) {
            append("[${s.name}]\n")
            append("  path = ${s.path.replace("%", "%%")}\n")
            append("  read only = ${if (s.readOnly) "yes" else "no"}\n")
        }
    }
}
