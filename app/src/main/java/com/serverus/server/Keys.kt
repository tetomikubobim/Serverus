package com.serverus.server

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.interfaces.RSAPrivateKey
import java.util.Date

/** FTPS 인증서와 SFTP 호스트 키. 한 번 만들어 계속 쓴다 (바뀌면 접속하는 쪽이 경고를 띄운다). */
class Keys(private val dir: File) {
    val file = File(dir, "server.p12")
    val pass = "serverus"   // 파일이 앱 전용 폴더에 있어 비밀번호는 형식상 필요할 뿐이다

    @Synchronized
    fun ensure() {
        if (file.length() > 0) return
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(3072) }.generateKeyPair()
        val name = X500Name("CN=Serverus")
        val now = System.currentTimeMillis()
        val cert = JcaX509v3CertificateBuilder(name, BigInteger(120, SecureRandom()), Date(now - 86_400_000), Date(now + 20L * 365 * 86_400_000), name, kp.public)
            .build(JcaContentSignerBuilder("SHA256withRSA").build(kp.private))
        val ks = KeyStore.getInstance("PKCS12").apply { load(null, null) }
        ks.setKeyEntry("k", kp.private, pass.toCharArray(), arrayOf(JcaX509CertificateConverter().getCertificate(cert)))
        val tmp = File(dir, "server.p12.tmp")
        tmp.outputStream().use { ks.store(it, pass.toCharArray()) }
        check(tmp.renameTo(file))
    }

    fun pair(): KeyPair {
        ensure()
        val ks = KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, pass.toCharArray()) } }
        return KeyPair(ks.getCertificate("k").publicKey, ks.getKey("k", pass.toCharArray()) as RSAPrivateKey)
    }
}
