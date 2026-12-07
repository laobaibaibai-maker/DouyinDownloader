package com.laobai.douyindl

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile

/** 轻量配置存储：ttwid 缓存 + 上次选择的下载目录 + 未完成下载的续传记录 */
object Prefs {

    private const val NAME = "douyin_dl"
    private const val KEY_TTWID = "ttwid"
    private const val KEY_TTWID_TIME = "ttwid_time"
    private const val KEY_TREE = "download_tree"
    private const val KEY_PENDING_PREFIX = "pending_"
    private const val KEY_BG_ASKED = "bg_asked"

    /** 一条未完成的下载：下次重新下载同一个作品时可以接着写 */
    data class Pending(
        val uri: Uri,
        val display: String,
        val mime: String,
        val name: String,
        val time: Long
    )

    private fun sp(ctx: Context) = ctx.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun getTtwid(ctx: Context): String? = sp(ctx).getString(KEY_TTWID, null)

    fun setTtwid(ctx: Context, value: String?) {
        sp(ctx).edit().putString(KEY_TTWID, value).putLong(KEY_TTWID_TIME, System.currentTimeMillis()).apply()
    }

    fun getTreeUri(ctx: Context): Uri? {
        val raw = sp(ctx).getString(KEY_TREE, null) ?: return null
        return runCatching { Uri.parse(raw) }.getOrNull()
    }

    fun setTreeUri(ctx: Context, uri: Uri?) {
        sp(ctx).edit().putString(KEY_TREE, uri?.toString()).apply()
    }

    // ---------------------------------------------------------- 续传记录
    fun getPending(ctx: Context, awemeId: String): Pending? {
        val raw = sp(ctx).getString(KEY_PENDING_PREFIX + awemeId, null) ?: return null
        val parts = raw.split('|')
        if (parts.size < 5) return null
        val uri = runCatching { Uri.parse(parts[0]) }.getOrNull() ?: return null
        val time = parts[4].toLongOrNull() ?: 0L
        return Pending(uri, parts[1], parts[2], parts[3], time)
    }

    fun setPending(ctx: Context, awemeId: String, p: Pending) {
        val raw = listOf(p.uri.toString(), p.display, p.mime, p.name, p.time.toString())
            .joinToString("|")
        sp(ctx).edit().putString(KEY_PENDING_PREFIX + awemeId, raw).apply()
    }

    fun clearPending(ctx: Context, awemeId: String) {
        sp(ctx).edit().remove(KEY_PENDING_PREFIX + awemeId).apply()
    }

    /** 是否已经提示过「允许后台运行」 */
    fun isBgAsked(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_BG_ASKED, false)

    fun setBgAsked(ctx: Context) {
        sp(ctx).edit().putBoolean(KEY_BG_ASKED, true).apply()
    }

    /** 界面展示用的保存位置文案 */
    fun downloadLabel(ctx: Context): String {
        val tree = getTreeUri(ctx)
        if (tree == null) return "内部存储/Movies/DouyinDownload"
        val name = runCatching { DocumentFile.fromTreeUri(ctx, tree)?.name }.getOrNull()
        return name ?: "已选择的文件夹"
    }
}
