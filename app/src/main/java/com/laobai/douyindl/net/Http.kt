package com.laobai.douyindl.net

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

/**
 * 极简 HTTP 客户端：只用 HttpURLConnection，避免引入 OkHttp 之类的额外依赖。
 * 手动处理 gzip 与重定向，方便拿到 302 的 Location（短链解析靠它）。
 */
object Http {

    const val MOBILE_UA =
        "Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) AppleWebKit/605.1.15 " +
            "(KHTML, like Gecko) Version/17.5 Mobile/15E148 Safari/604.1"

    const val PC_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/131.0.0.0 Safari/537.36"

    data class Resp(
        val code: Int,
        val body: String,
        val location: String?,
        val setCookies: List<String>
    ) {
        val ok: Boolean get() = code in 200..299
    }

    fun get(
        url: String,
        headers: Map<String, String> = emptyMap(),
        followRedirects: Boolean = true,
        timeout: Int = 20_000
    ): Resp {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = followRedirects
                connectTimeout = timeout
                readTimeout = timeout
                requestMethod = "GET"
                setRequestProperty("User-Agent", MOBILE_UA)
                setRequestProperty(
                    "Accept",
                    "text/html,application/xhtml+xml,application/xml;q=0.9,application/json;q=0.9,*/*;q=0.8"
                )
                setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                setRequestProperty("Accept-Encoding", "gzip")
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            val code = conn.responseCode
            val location = conn.getHeaderField("Location")
            val cookies = mutableListOf<String>()
            conn.headerFields?.forEach { (key, values) ->
                if (key != null && key.equals("Set-Cookie", ignoreCase = true)) {
                    cookies.addAll(values)
                }
            }
            val body = readBody(conn, code)
            return Resp(code, body, location, cookies)
        } finally {
            conn?.disconnect()
        }
    }

    fun postJson(
        url: String,
        json: String,
        headers: Map<String, String> = emptyMap(),
        timeout: Int = 15_000
    ): Resp {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                instanceFollowRedirects = true
                connectTimeout = timeout
                readTimeout = timeout
                setRequestProperty("User-Agent", PC_UA)
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "application/json")
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            conn.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val cookies = mutableListOf<String>()
            conn.headerFields?.forEach { (key, values) ->
                if (key != null && key.equals("Set-Cookie", ignoreCase = true)) {
                    cookies.addAll(values)
                }
            }
            return Resp(code, readBody(conn, code), conn.getHeaderField("Location"), cookies)
        } finally {
            conn?.disconnect()
        }
    }

    /** 只探测响应头，用于校验视频直链是否可用 */
    fun probe(url: String, headers: Map<String, String> = emptyMap(), timeout: Int = 15_000): Pair<Int, String> {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = timeout
                readTimeout = timeout
                requestMethod = "GET"
                setRequestProperty("User-Agent", MOBILE_UA)
                setRequestProperty("Range", "bytes=0-1023")
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            return conn.responseCode to (conn.contentType ?: "")
        } finally {
            conn?.disconnect()
        }
    }

    /** 打开一个下载连接（调用方负责断开） */
    fun openStream(url: String, headers: Map<String, String> = emptyMap(), timeout: Int = 30_000): HttpURLConnection {
        return (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = timeout
            readTimeout = timeout
            requestMethod = "GET"
            setRequestProperty("User-Agent", MOBILE_UA)
            setRequestProperty("Accept", "*/*")
            setRequestProperty("Accept-Encoding", "identity")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
    }

    private fun readBody(conn: HttpURLConnection, code: Int): String {
        val raw: InputStream = try {
            if (code in 200..299) conn.inputStream else conn.errorStream
        } catch (e: Exception) {
            null
        } ?: return ""
        val encoding = conn.contentEncoding
        val input = if (encoding != null && encoding.contains("gzip", ignoreCase = true)) {
            GZIPInputStream(raw)
        } else {
            raw
        }
        return input.use { stream ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = stream.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
                if (out.size() > 8 * 1024 * 1024) break // 防御：页面不可能这么大
            }
            out.toString(Charsets.UTF_8.name())
        }
    }
}
