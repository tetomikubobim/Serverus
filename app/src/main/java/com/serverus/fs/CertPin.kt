package com.serverus.fs

import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.X509TrustManager

/**
 * 집 서버는 자체 서명 인증서라 인증기관으로 확인할 수 없다. 처음 접속할 때의 지문을 기억하고,
 * 나중에 달라지면 막는다 (ssh 의 known_hosts 와 같은 방식).
 */
class CertPin(private val get: (String) -> String?, private val put: (String, String) -> Unit) {
    fun check(host: String, port: Int, encoded: ByteArray): Boolean {
        val now = MessageDigest.getInstance("SHA-256").digest(encoded).joinToString("") { "%02x".format(it) }
        val key = "$host:$port"
        val old = get(key)
        if (old == null) put(key, now)
        return old == null || old == now
    }

    fun trustManager(host: String, port: Int) = object : X509TrustManager {
        override fun checkClientTrusted(c: Array<X509Certificate>, a: String) = throw CertificateException()
        override fun checkServerTrusted(c: Array<X509Certificate>, a: String) {
            if (!check(host, port, c[0].encoded)) throw CertificateException("서버 인증서가 지난번과 다릅니다. 서버를 새로 설치한 게 아니라면 접속하지 마세요.")
        }
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
}
