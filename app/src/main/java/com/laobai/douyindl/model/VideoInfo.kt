package com.laobai.douyindl.model

/** 解析出来的作品信息 */
data class VideoInfo(
    val awemeId: String,
    val title: String,
    val author: String,
    val coverUrl: String?,
    val durationMs: Long,
    /** 无水印地址候选，按优先级排序，下载时逐个尝试 */
    val videoUrls: List<String>,
    /** 图文作品的图片列表 */
    val imageUrls: List<String> = emptyList()
) : java.io.Serializable {
    val isImagePost: Boolean get() = videoUrls.isEmpty() && imageUrls.isNotEmpty()

    val durationText: String
        get() {
            if (durationMs <= 0) return ""
            val totalSec = durationMs / 1000
            val m = totalSec / 60
            val s = totalSec % 60
            return if (m > 0) "${m}分${s}秒" else "${s}秒"
        }
}

class ParseException(message: String) : Exception(message)
