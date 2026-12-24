package com.serverus.server

import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 서버 기록. 앱이 죽어도 남도록 파일에 바로 쓴다. */
class SvLog(private val file: File) {
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)

    @Synchronized
    fun add(msg: String) {
        Log.i("Serverus", msg)
        runCatching {
            if (file.length() > 300_000) {
                val keep = file.readLines().takeLast(1000)
                file.writeText(keep.joinToString("\n", postfix = "\n"))
            }
            file.appendText("${fmt.format(Date())}  $msg\n")
        }
    }

    @Synchronized
    fun tail(n: Int): List<String> = runCatching { file.readLines().takeLast(n) }.getOrDefault(emptyList())
}
