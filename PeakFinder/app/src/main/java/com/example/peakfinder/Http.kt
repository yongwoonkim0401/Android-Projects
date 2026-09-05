package com.example.peakfinder

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/** 아주 단순한 GET 클라이언트 (백그라운드 스레드에서만 호출할 것) */
object Http {

    /** 실패하면 null 을 돌려준다. */
    fun get(url: String, headers: Map<String, String> = emptyMap()): String? {
        val conn: HttpURLConnection
        try {
            conn = URL(url).openConnection() as HttpURLConnection
        } catch (_: Exception) {
            return null
        }
        return try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.let {
                BufferedReader(InputStreamReader(it, "UTF-8")).use { r -> r.readText() }
            }
            if (code in 200..299) body else null
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }
}
