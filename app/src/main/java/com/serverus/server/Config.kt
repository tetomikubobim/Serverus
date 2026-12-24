package com.serverus.server

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class Share(val name: String, val path: String, val readOnly: Boolean = false)

/** 화면이 쓰고 서버 프로세스가 읽는 설정. 앱 전용 폴더의 JSON 파일 하나다. */
data class Config(
    val enabled: Boolean = false,
    val user: String = "serverus",
    val password: String = "",
    val smbPort: Int = 4450,
    val shareInternal: Boolean = true,
    val shareExternal: Boolean = true,
    val extraShares: List<Share> = emptyList(),
    val http: Boolean = true,
    val httpPort: Int = 8088,
    val ftp: Boolean = false,
    val ftpPort: Int = 2121,
    val sftp: Boolean = false,
    val sftpPort: Int = 2222,
    val dlna: Boolean = false,
) {
    fun toJson(): String = JSONObject()
        .put("enabled", enabled).put("user", user).put("password", password).put("smbPort", smbPort)
        .put("http", http).put("httpPort", httpPort).put("ftp", ftp).put("ftpPort", ftpPort)
        .put("sftp", sftp).put("sftpPort", sftpPort).put("dlna", dlna)
        .put("shareInternal", shareInternal).put("shareExternal", shareExternal)
        .put("extraShares", JSONArray(extraShares.map {
            JSONObject().put("name", it.name).put("path", it.path).put("readOnly", it.readOnly)
        }))
        .toString(1)

    companion object {
        fun parse(text: String): Config {
            val o = JSONObject(text)
            val d = Config()
            val extra = o.optJSONArray("extraShares") ?: JSONArray()
            return Config(
                enabled = o.optBoolean("enabled", d.enabled),
                user = o.optString("user", d.user),
                password = o.optString("password", d.password),
                smbPort = o.optInt("smbPort", d.smbPort),
                shareInternal = o.optBoolean("shareInternal", d.shareInternal),
                shareExternal = o.optBoolean("shareExternal", d.shareExternal),
                http = o.optBoolean("http", d.http), httpPort = o.optInt("httpPort", d.httpPort),
                ftp = o.optBoolean("ftp", d.ftp), ftpPort = o.optInt("ftpPort", d.ftpPort),
                sftp = o.optBoolean("sftp", d.sftp), sftpPort = o.optInt("sftpPort", d.sftpPort),
                dlna = o.optBoolean("dlna", d.dlna),
                extraShares = (0 until extra.length()).map {
                    val s = extra.getJSONObject(it)
                    Share(s.getString("name"), s.getString("path"), s.optBoolean("readOnly"))
                },
            )
        }

        private fun file(dir: File) = File(dir, "config.json")

        fun load(dir: File): Config =
            runCatching { parse(file(dir).readText()) }.getOrDefault(Config())

        /** 쓰는 도중에 죽어도 설정이 깨지지 않게 새 파일로 쓰고 바꿔치기한다 */
        fun save(dir: File, c: Config) {
            val tmp = File(dir, "config.json.tmp")
            tmp.writeText(c.toJson())
            check(tmp.renameTo(file(dir))) { "설정 저장 실패" }
        }
    }
}
