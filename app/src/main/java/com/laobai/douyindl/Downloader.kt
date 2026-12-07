package com.laobai.douyindl

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.documentfile.provider.DocumentFile
import com.laobai.douyindl.model.ParseException
import com.laobai.douyindl.model.VideoInfo
import com.laobai.douyindl.net.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.nio.channels.Channels
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 下载器：优先写到用户选的 SAF 目录，没选就落到 Movies/DouyinDownload（相册可见）。
 *
 * 支持断点续传：每次尝试先问目标文件已落盘多少字节，用 `Range: bytes=N-`
 * 只要服务端回 206 就接着写；回 200 说明不支持续传，从头覆盖。
 */
object Downloader {

    data class Result(val files: List<Uri>, val labels: List<String>)

    private const val SUB_DIR = "DouyinDownload"
    private const val HEADER_REFERER = "https://www.douyin.com/"
    private const val MAX_ATTEMPTS = 8
    private const val BUFFER = 128 * 1024

    /** 未完成文件的保留时长，超过就当作垃圾清掉 */
    private const val PENDING_TTL_MS = 12 * 60 * 60 * 1000L

    /** 当前在用的连接：取消/暂停时主动断开，避免卡在 read() 里几秒才反应 */
    @Volatile
    private var activeConnection: HttpURLConnection? = null

    /** 暂停请求：和取消不同，暂停要保住已下载的字节 */
    @Volatile
    private var pauseRequested = false

    /**
     * 是否是「用户主动点取消」。
     * 只有它为 true 才允许删除未完成的文件——服务被系统停掉、进程被回收、
     * 关屏被限制后台这类中断，必须保住已下载的字节，否则用户白下几百 MB。
     */
    @Volatile
    private var userCancel = false

    private val contentRangeRegex = Regex("""bytes\s+(\d+)-(\d+)/(\d+|\*)""")

    class PauseException : Exception("已暂停")

    fun abortActive() {
        runCatching { activeConnection?.disconnect() }
    }

    /** 请求暂停：打断当前连接，writeStream 会抛 PauseException 并把进度留在文件里 */
    fun requestPause() {
        pauseRequested = true
        abortActive()
    }

    fun clearPause() {
        pauseRequested = false
    }

    fun isPauseRequested(): Boolean = pauseRequested

    /** 用户在界面上点了「取消」——这时才允许丢弃残留文件 */
    fun markUserCancel() {
        userCancel = true
        abortActive()
    }

    fun clearUserCancel() {
        userCancel = false
    }

    fun isUserCancel(): Boolean = userCancel

    suspend fun download(
        ctx: Context,
        info: VideoInfo,
        onProgress: (downloaded: Long, total: Long) -> Unit
    ): Result = withContext(Dispatchers.IO) {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val base = buildBaseName(info, stamp)

        if (info.isImagePost) {
            val uris = mutableListOf<Uri>()
            val labels = mutableListOf<String>()
            val total = info.imageUrls.size
            info.imageUrls.forEachIndexed { index, url ->
                currentCoroutineContext().ensureActive()
                val (mime, ext) = imageType(url)
                val name = "${base}_${(index + 1).toString().padStart(2, '0')}$ext"
                val sink = createSink(ctx, name, mime)
                try {
                    onProgress(index.toLong(), total.toLong())
                    writeStream(url, sink)
                    onProgress(index + 1L, total.toLong())
                    sink.commit()
                    uris += sink.uri
                    labels += sink.display
                } catch (e: PauseException) {
                    throw e
                } catch (e: Exception) {
                    sink.rollback()
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    if (index == 0) throw ParseException("图片下载失败：${e.message ?: "网络异常"}")
                }
            }
            if (uris.isEmpty()) throw ParseException("图片下载失败")
            return@withContext Result(uris, labels)
        }

        val name = "$base.mp4"
        var lastError: Exception? = null
        for (url in info.videoUrls) {
            currentCoroutineContext().ensureActive()
            val sink = obtainVideoSink(ctx, info.awemeId, name)
            try {
                writeStream(url, sink, onProgress)
                sink.commit()
                Prefs.clearPending(ctx, info.awemeId)
                return@withContext Result(listOf(sink.uri), listOf(sink.display))
            } catch (e: PauseException) {
                // 暂停：保留已下载的字节，什么都不清理
                throw e
            } catch (e: kotlinx.coroutines.CancellationException) {
                // 只有用户主动取消才丢弃残留；服务被系统停掉时保住已下载的字节
                if (userCancel) {
                    sink.rollback()
                    Prefs.clearPending(ctx, info.awemeId)
                }
                throw e
            } catch (e: Exception) {
                // 网络失败：保留已下载的字节，下次重新下载同一作品可以续传
                lastError = e
            }
        }
        throw ParseException("下载失败：${lastError?.message ?: "视频地址全部失效，重新解析试试"}")
    }

    /**
     * 拿到视频写入目标：
     * 优先复用同一作品上次没下完的文件（真正的跨会话断点续传），
     * 没有可用记录才新建，并登记到 Prefs 供下次比对。
     */
    private suspend fun obtainVideoSink(ctx: Context, awemeId: String, name: String): Sink {
        val old = Prefs.getPending(ctx, awemeId)
        if (old != null) {
            val fresh = System.currentTimeMillis() - old.time < PENDING_TTL_MS
            val reusable = fresh && old.mime.startsWith("video") && old.name.endsWith(".mp4")
            if (reusable) {
                val sink = sinkFrom(ctx, old)
                if (sink.currentSize() > 0L) return sink
                sink.rollback()
            } else {
                sinkFrom(ctx, old).rollback()
            }
            Prefs.clearPending(ctx, awemeId)
        }
        val sink = createSink(ctx, name, "video/mp4")
        Prefs.setPending(
            ctx,
            awemeId,
            Prefs.Pending(sink.uri, sink.display, sink.mime, sink.name, System.currentTimeMillis())
        )
        return sink
    }

    // ---------------------------------------------------------------- 传输

    private suspend fun writeStream(
        url: String,
        sink: Sink,
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ) {
        var attempt = 0
        var lastError: Exception? = null
        /** 服务端回了 206 但区间起点不对时，禁用 Range 整段重来一次 */
        var allowRange = true

        while (attempt < MAX_ATTEMPTS) {
            currentCoroutineContext().ensureActive()
            if (pauseRequested) throw PauseException()
            attempt++
            var conn: HttpURLConnection? = null
            try {
                var have = sink.currentSize()
                conn = Http.openStream(url, mapOf("Referer" to HEADER_REFERER))
                activeConnection = conn
                if (allowRange && have > 0) conn.setRequestProperty("Range", "bytes=$have-")

                val code = conn.responseCode
                if (code == 416) {
                    return // 已经下满了，服务端拒绝越界区间
                }
                if (code !in 200..299) {
                    // 4xx 基本都是链接失效，重试没意义
                    throw ParseException("服务器返回 $code")
                }

                val partial = code == HttpURLConnection.HTTP_PARTIAL
                if (partial) {
                    // 校验服务端给的区间起点，起点不对就继续写会得到错乱的文件
                    val range = conn.getHeaderField("Content-Range")
                    val start = range?.let { contentRangeRegex.find(it)?.groupValues?.get(1)?.toLongOrNull() }
                    if (start == null || start != have) {
                        allowRange = false
                        throw ParseException("续传起点不匹配（$range），改为整段重下")
                    }
                } else {
                    have = 0L // 服务端不认 Range，整段重来
                }
                val remain = conn.contentLengthLong
                val total = if (remain > 0) have + remain else -1L
                if (total > 0 && have >= total) return

                if (BuildConfig.DEBUG) {
                    android.util.Log.d(
                        "DouyinDL",
                        "第 $attempt 次尝试 code=$code 续传=$partial 已有=${have}B 总计=${total}B"
                    )
                }

                var done = have
                onProgress(done, total)

                conn.inputStream.use { input ->
                    sink.open(partial, have).use { out ->
                        val buf = ByteArray(BUFFER)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            if (pauseRequested) throw PauseException()
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            done += n
                            onProgress(done, total)
                        }
                        out.flush()
                    }
                }

                if (total > 0 && done < total) {
                    throw ParseException("连接中断（$done/$total）")
                }
                if (done <= 0) throw ParseException("服务器没有返回内容")
                return
            } catch (e: PauseException) {
                throw e
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // 暂停优先于一切：连接是被我们自己断开的
                if (pauseRequested) throw PauseException()
                // 连接被 abortActive() 打断，或协程已取消：都当作取消处理
                if (!currentCoroutineContext().isActive) {
                    throw kotlinx.coroutines.CancellationException("已取消下载")
                }
                if (e is ParseException) {
                    lastError = e
                    // 明确的服务端错误，重试没意义
                    if (e.message?.startsWith("服务器返回 4") == true) throw e
                    if (attempt >= MAX_ATTEMPTS) throw e
                } else {
                    lastError = e
                    if (attempt >= MAX_ATTEMPTS) {
                        throw ParseException("下载失败：${describe(e)}")
                    }
                }
                delay(backoff(attempt))
            } finally {
                if (activeConnection === conn) activeConnection = null
                conn?.disconnect()
            }
        }
        throw ParseException("下载失败：${lastError?.message ?: "网络异常"}")
    }

    private fun describe(e: Exception): String = when (e) {
        is SocketTimeoutException -> "网络超时，已保存的进度会在重试时续传"
        is java.net.UnknownHostException -> "网络连不上"
        else -> e.message ?: "网络异常"
    }

    private fun backoff(attempt: Int): Long = (500L * attempt).coerceAtMost(4000L)

    // ---------------------------------------------------------------- 目标文件

    private class Sink(
        val uri: Uri,
        val display: String,
        val mime: String,
        val name: String,
        /** 目标文件当前已写入的字节数，用于续传 */
        val currentSize: () -> Long,
        /** 打开输出流，append=true 时从 [from] 位置接着写，否则截断重写 */
        val open: (append: Boolean, from: Long) -> OutputStream,
        val commit: () -> Unit,
        val rollback: () -> Unit
    )

    private fun createSink(ctx: Context, name: String, mime: String): Sink {
        val tree = Prefs.getTreeUri(ctx)
        if (tree != null) {
            val dir = DocumentFile.fromTreeUri(ctx, tree)
            if (dir != null && dir.canWrite()) {
                val file = dir.createFile(mime, name)
                    ?: throw ParseException("无法在所选目录创建文件")
                return contentSink(
                    ctx = ctx,
                    uri = file.uri,
                    display = "${dir.name ?: "所选目录"}/$name",
                    mime = mime,
                    name = name,
                    commit = {},
                    rollback = { runCatching { file.delete() } }
                )
            }
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            createMediaStoreSink(ctx, name, mime)
        } else {
            createLegacySink(name, mime)
        }
    }

    /** 恢复一条历史未完成记录，重新指向那个文件继续写 */
    private fun sinkFrom(ctx: Context, p: Prefs.Pending): Sink = contentSink(
        ctx = ctx,
        uri = p.uri,
        display = p.display,
        mime = p.mime,
        name = p.name,
        commit = {
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            runCatching { ctx.contentResolver.update(p.uri, done, null, null) }
        },
        rollback = { runCatching { ctx.contentResolver.delete(p.uri, null, null) } }
    )

    private fun contentSink(
        ctx: Context,
        uri: Uri,
        display: String,
        mime: String,
        name: String,
        commit: () -> Unit,
        rollback: () -> Unit
    ): Sink {
        val resolver = ctx.contentResolver
        return Sink(
            uri = uri,
            display = display,
            mime = mime,
            name = name,
            currentSize = { sizeOf(resolver, uri) },
            open = { append, from -> openContent(resolver, uri, append, from) },
            commit = commit,
            rollback = rollback
        )
    }

    private fun createMediaStoreSink(ctx: Context, name: String, mime: String): Sink {
        val isVideo = mime.startsWith("video")
        val collection = if (isVideo) {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        val relative = (if (isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES) +
            "/" + SUB_DIR
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relative)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = ctx.contentResolver
        val uri = resolver.insert(collection, values) ?: throw ParseException("无法创建媒体文件")
        return contentSink(
            ctx = ctx,
            uri = uri,
            display = "$relative/$name",
            mime = mime,
            name = name,
            commit = {
                val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                runCatching { resolver.update(uri, done, null, null) }
            },
            rollback = { runCatching { resolver.delete(uri, null, null) } }
        )
    }

    @Suppress("DEPRECATION")
    private fun createLegacySink(name: String, mime: String): Sink {
        val dirName = if (mime.startsWith("video")) {
            Environment.DIRECTORY_MOVIES
        } else {
            Environment.DIRECTORY_PICTURES
        }
        val dir = File(Environment.getExternalStoragePublicDirectory(dirName), SUB_DIR)
        if (!dir.exists() && !dir.mkdirs()) throw ParseException("无法创建下载目录")
        val file = File(dir, name)
        return Sink(
            uri = Uri.fromFile(file),
            display = "$dirName/$SUB_DIR/$name",
            mime = mime,
            name = name,
            currentSize = { if (file.exists()) file.length() else 0L },
            open = { append, _ -> FileOutputStream(file, append) },
            commit = {},
            rollback = { runCatching { file.delete() } }
        )
    }

    /** 目标文件已落盘的字节数；查询失败按 0 处理，最多退化成从头下载 */
    private fun sizeOf(resolver: ContentResolver, uri: Uri): Long {
        val size = runCatching {
            resolver.openFileDescriptor(uri, "rw")?.use { it.statSize } ?: 0L
        }.getOrDefault(0L)
        return if (size > 0) size else 0L
    }

    /**
     * 打开写入流。
     * append 时用文件描述符定位到 [from] 再写，这样 SAF / MediaStore 都能可靠续传。
     */
    private fun openContent(
        resolver: ContentResolver,
        uri: Uri,
        append: Boolean,
        from: Long
    ): OutputStream {
        if (!append || from <= 0L) {
            return resolver.openOutputStream(uri, "w") ?: throw ParseException("写入失败")
        }
        val pfd = resolver.openFileDescriptor(uri, "rw")
            ?: throw ParseException("无法定位已下载的文件，续传失败")
        try {
            val fos = FileOutputStream(pfd.fileDescriptor)
            val channel = fos.channel
            channel.position(from)
            return ClosingStream(Channels.newOutputStream(channel), pfd)
        } catch (e: Exception) {
            runCatching { pfd.close() }
            throw e
        }
    }

    /** 关闭底层流的同时释放 ParcelFileDescriptor */
    private class ClosingStream(
        private val out: OutputStream,
        private val pfd: ParcelFileDescriptor
    ) : OutputStream() {
        override fun write(b: Int) = out.write(b)
        override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
        override fun flush() = out.flush()
        override fun close() {
            runCatching { out.close() }
            runCatching { pfd.close() }
        }
    }

    // ---------------------------------------------------------------- 命名

    /** 抖音图文作品多是 webp，按 URL 判定实际格式，避免存成 .jpg 打不开 */
    private fun imageType(url: String): Pair<String, String> {
        val u = url.lowercase()
        return when {
            u.contains("webp") -> "image/webp" to ".webp"
            u.contains(".png") -> "image/png" to ".png"
            else -> "image/jpeg" to ".jpg"
        }
    }

    private fun buildBaseName(info: VideoInfo, stamp: String): String {
        val author = sanitize(info.author).take(12)
        val title = sanitize(info.title).take(24)
        val parts = listOf(author, title, stamp).filter { it.isNotBlank() }
        return parts.joinToString("_")
    }

    private fun sanitize(raw: String): String {
        return raw.replace(Regex("""[\\/:*?"<>|\r\n\t#]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .trim('.', ' ')
    }
}
