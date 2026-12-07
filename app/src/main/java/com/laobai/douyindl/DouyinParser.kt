package com.laobai.douyindl

import android.content.Context
import com.laobai.douyindl.model.ParseException
import com.laobai.douyindl.model.VideoInfo
import com.laobai.douyindl.net.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * 抖音解析器。
 *
 * 链路（2026-12 实测可用）：
 *  1. 分享短链 v.douyin.com/xxx  → 302 → 拿到 19 位 aweme_id
 *  2. 带上 ttwid cookie 请求 m.douyin.com/share/video/{id}，页面 SSR 出 window._ROUTER_DATA
 *  3. 从 item_list[0].video.play_addr.uri 拿到 video_id
 *  4. 拼 https://aweme.snssdk.com/aweme/v1/play/ 即无水印直链（playwm 是带水印版）
 */
object DouyinParser {

    private val URL_REGEX =
        Regex("""https?://[^\s"'<>，。、；！？）】」』]+""", RegexOption.IGNORE_CASE)
    private val AWEME_ID_REGEX =
        Regex("""(?:video|note|share/video|share/note)/(\d{15,25})""")
    private val QUERY_ID_REGEX =
        Regex("""(?:modal_id|aweme_id|item_id|item_ids)=(\d{15,25})""")

    private const val TTWID_URL = "https://ttwid.bytedance.com/ttwid/union/register/"
    private const val TTWID_BODY =
        """{"region":"cn","aid":1768,"needFid":false,"service":"www.ixigua.com","migrate_info":{"ticket":"","source":"node"},"cbUrlProtocol":"https","union":true}"""

    suspend fun parse(ctx: Context, rawText: String): VideoInfo = withContext(Dispatchers.IO) {
        val link = extractUrl(rawText)
            ?: throw ParseException("没找到链接，把整段分享文案或者 v.douyin.com 链接贴进来")
        val awemeId = resolveAwemeId(link)
            ?: throw ParseException("链接解析失败，请确认链接完整（v.douyin.com 后面那段也要有）")
        fetchDetail(ctx, awemeId)
    }

    /** 从一段分享文案里抠出第一个 http 链接 */
    fun extractUrl(text: String): String? {
        val m = URL_REGEX.find(text) ?: return null
        return m.value.trimEnd('.', ',', '!', '?', ')', ';', ':', '，', '。', '！', '？', '）')
    }

    /** 跟随短链重定向，拿 aweme_id */
    private fun resolveAwemeId(link: String): String? {
        idFromText(link)?.let { return it }
        var current = link
        repeat(8) {
            val resp = runCatching {
                Http.get(current, followRedirects = false, timeout = 15_000)
            }.getOrNull() ?: return@repeat

            idFromText(current)?.let { return it }
            idFromText(resp.body)?.let { return it }

            val loc = resp.location
            if (loc.isNullOrBlank()) return null
            current = when {
                loc.startsWith("http") -> loc
                loc.startsWith("//") -> "https:$loc"
                loc.startsWith("/") -> "https://v.douyin.com$loc"
                else -> return null
            }
            idFromText(current)?.let { return it }
        }
        return idFromText(current)
    }

    private fun idFromText(text: String): String? {
        AWEME_ID_REGEX.find(text)?.groupValues?.get(1)?.let { return it }
        QUERY_ID_REGEX.find(text)?.groupValues?.get(1)?.let { return it }
        return null
    }

    private fun fetchDetail(ctx: Context, awemeId: String): VideoInfo {
        var ttwid = Prefs.getTtwid(ctx)
        var item = ttwid?.let { runCatching { requestDetail(awemeId, it) }.getOrNull() }

        if (item == null) {
            ttwid = registerTtwid() ?: throw ParseException("获取抖音访问凭证失败，检查下网络")
            Prefs.setTtwid(ctx, ttwid)
            item = runCatching { requestDetail(awemeId, ttwid) }.getOrNull()
        }
        if (item == null) throw ParseException("解析失败：作品可能已删除、私密，或该链接不是视频作品")
        return buildInfo(awemeId, item)
    }

    /** 拿分享页 SSR 数据里的 item */
    private fun requestDetail(awemeId: String, ttwid: String): JSONObject? {
        val urls = listOf(
            "https://m.douyin.com/share/video/$awemeId",
            "https://m.douyin.com/share/note/$awemeId",
            "https://www.iesdouyin.com/share/video/$awemeId/"
        )
        val headers = mapOf(
            "Cookie" to "ttwid=$ttwid",
            "Referer" to "https://www.douyin.com/"
        )
        for (u in urls) {
            val resp = runCatching { Http.get(u, headers) }.getOrNull() ?: continue
            if (!resp.ok) continue
            extractItem(resp.body)?.let { return it }
        }
        return null
    }

    /** 解析 window._ROUTER_DATA 里的 item_list[0] */
    private fun extractItem(html: String): JSONObject? {
        val marker = "window._ROUTER_DATA"
        val idx = html.indexOf(marker)
        if (idx < 0) return null
        val jsonText = sliceJsonObject(html, idx + marker.length) ?: return null
        val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return null
        val loader = root.optJSONObject("loaderData") ?: return null

        val keys = loader.keys()
        while (keys.hasNext()) {
            val page = loader.optJSONObject(keys.next()) ?: continue
            val res = page.optJSONObject("videoInfoRes") ?: continue
            val list: JSONArray = res.optJSONArray("item_list") ?: continue
            if (list.length() > 0) return list.optJSONObject(0)
        }
        return null
    }

    /** 从 startIndex 开始找第一个 { 并做括号配对（跳过字符串内的括号） */
    private fun sliceJsonObject(text: String, startIndex: Int): String? {
        val start = text.indexOf('{', startIndex)
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        var i = start
        while (i < text.length) {
            val c = text[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) return text.substring(start, i + 1)
                    }
                }
            }
            i++
        }
        return null
    }

    private fun buildInfo(awemeId: String, item: JSONObject): VideoInfo {
        val video = item.optJSONObject("video") ?: JSONObject()
        val author = item.optJSONObject("author")?.optString("nickname").orEmpty()

        val title = item.optString("desc").ifBlank { "抖音作品_$awemeId" }
        val cover = video.optJSONObject("cover")
            ?.optJSONArray("url_list")?.optString(0).orEmpty()
            .ifBlank {
                video.optJSONObject("origin_cover")
                    ?.optJSONArray("url_list")?.optString(0).orEmpty()
            }

        val duration = video.optLong("duration", 0L)

        // ---- 无水印地址 ----
        val candidates = LinkedHashSet<String>()
        val uri = video.optJSONObject("play_addr")?.optString("uri").orEmpty()
        if (uri.isNotBlank()) {
            // play 接口 = 无水印；playwm = 带水印
            candidates += "https://aweme.snssdk.com/aweme/v1/play/?video_id=$uri&ratio=1080p&line=0"
            candidates += "https://aweme.snssdk.com/aweme/v1/play/?video_id=$uri&ratio=720p&line=0"
            candidates += "https://aweme.snssdk.com/aweme/v1/play/?video_id=$uri&line=0"
        }
        // 兜底：把页面给的 playwm 直接改成 play
        val rawList = video.optJSONObject("play_addr")?.optJSONArray("url_list")
        if (rawList != null) {
            for (i in 0 until rawList.length()) {
                val u = rawList.optString(i)
                if (u.isBlank()) continue
                candidates += u.replace("/aweme/v1/playwm/", "/aweme/v1/play/")
            }
        }

        // ---- 图文作品 ----
        val images = mutableListOf<String>()
        val imageArr = item.optJSONArray("images")
        if (imageArr != null) {
            for (i in 0 until imageArr.length()) {
                val img = imageArr.optJSONObject(i) ?: continue
                val u = img.optJSONArray("url_list")?.optString(0).orEmpty()
                if (u.isNotBlank()) images += u
            }
        }

        val ordered = candidates.toList()
        val usable = if (ordered.isEmpty()) emptyList() else pickUsable(ordered)

        return VideoInfo(
            awemeId = awemeId,
            title = title,
            author = author,
            coverUrl = cover.ifBlank { null },
            durationMs = duration,
            videoUrls = usable,
            imageUrls = images
        )
    }

    /** 探测第一个真正能下的地址，全都探测失败就原样返回（交给下载器再试） */
    private fun pickUsable(urls: List<String>): List<String> {
        val headers = mapOf("Referer" to "https://www.douyin.com/")
        for (u in urls) {
            val res = runCatching { Http.probe(u, headers) }.getOrNull() ?: continue
            val (code, type) = res
            if (code in 200..299 && (type.contains("video", true) || type.contains("octet-stream", true))) {
                return listOf(u) + urls.filter { it != u }
            }
        }
        return urls
    }

    /** 注册 ttwid（抖音全站通用的匿名访客凭证，效期一年） */
    fun registerTtwid(): String? {
        val resp = runCatching {
            Http.postJson(
                TTWID_URL,
                TTWID_BODY,
                mapOf("Origin" to "https://www.douyin.com", "Referer" to "https://www.douyin.com/")
            )
        }.getOrNull() ?: return null
        val re = Regex("""ttwid=([^;]+)""")
        for (c in resp.setCookies) {
            val m = re.find(c)
            if (m != null) return m.groupValues[1].trim()
        }
        Regex("""ttwid=([^;]+)""").find(resp.body)?.let { return it.groupValues[1].trim() }
        return null
    }
}
