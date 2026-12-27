package com.serverus

import android.app.Application
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.security.Security

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        com.serverus.core.Core.init(this)
        runCatching { com.serverus.core.Update.schedule(this) }
        // 안드로이드에 든 "BC" 는 기능이 빠진 판이라 SSH 가 안 된다. 순서는 맨 뒤로 두어 기본 TLS 는 그대로 쓴다.
        Security.removeProvider("BC")
        Security.addProvider(BouncyCastleProvider())
        // SSH 라이브러리들이 느린 자바 암호화를 고집하지 않고 기기의 하드웨어 암호화를 먼저 쓰게 한다
        net.schmizz.sshj.common.SecurityUtils.setRegisterBouncyCastle(false)
        net.schmizz.sshj.common.SecurityUtils.setSecurityProvider(null)
        System.setProperty("org.apache.sshd.security.registrars", "none")
    }
}
