package com.laobai.douyindl

import android.Manifest
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.laobai.douyindl.databinding.ActivityMainBinding
import com.laobai.douyindl.model.VideoInfo
import com.laobai.douyindl.net.Http
import com.laobai.douyindl.ui.showAboutDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var currentInfo: VideoInfo? = null

    /** 解析/其他占用中 */
    private var busy = false

    /** 由 DownloadState 驱动 */
    private var downloading = false

    private var lastPhase = DownloadState.Phase.IDLE

    private val pickDirectory =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri == null) return@registerForActivityResult
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            runCatching { contentResolver.takePersistableUriPermission(uri, flags) }
            Prefs.setTreeUri(this, uri)
            updateDirLabel()
            toast("保存位置已更新")
        }

    private val requestStorage =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) toast("没有存储权限，老系统上无法保存到相册")
        }

    private val requestNotification =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        updateDirLabel()

        binding.tvAboutSub.text = "版本 ${BuildConfig.VERSION_NAME} · 开源地址与实现说明"
        binding.cardAbout.setOnClickListener { showAboutDialog() }

        binding.btnPaste.setOnClickListener { pasteFromClipboard() }
        binding.btnClear.setOnClickListener { clearInput() }
        binding.btnParse.setOnClickListener { doParse(binding.etInput.text?.toString().orEmpty()) }
        binding.btnDownload.setOnClickListener { onDownloadClick() }
        binding.btnDir.setOnClickListener { pickDirectory.launch(null) }
        binding.btnPause.setOnClickListener {
            android.util.Log.d("DouyinDL", "click pause, phase=${DownloadState.current.phase}")
            when (DownloadState.current.phase) {
                DownloadState.Phase.RUNNING -> DownloadService.pause(this)
                DownloadState.Phase.PAUSED -> DownloadService.resume(this)
                else -> Unit
            }
        }
        binding.btnCancel.setOnClickListener { DownloadService.cancel(this) }

        askPermissions()
        observeDownload()
        restoreSession()
        // 输入框内容变化时刷新「清空」按钮可用性
        binding.etInput.doAfterTextChanged { updateControls() }
        updateControls()

        if (savedInstanceState == null) handleShareIntent(intent)
    }

    /** Activity 被回收重建后，把下载中的作品卡片恢复出来 */
    private fun restoreSession() {
        if (currentInfo != null) return
        val info = DownloadState.info ?: return
        if (!DownloadState.isBusy) return
        currentInfo = info
        showResult(info, scroll = false)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    private fun askPermissions() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val ok = ContextCompat.checkSelfPermission(
                this, Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            if (!ok) requestStorage.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val ok = ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!ok) requestNotification.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // ------------------------------------------------------------ 状态订阅

    private fun observeDownload() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                DownloadState.flow.collect { render(it) }
            }
        }
    }

    private fun render(state: DownloadState.Snapshot) {
        when (state.phase) {
            DownloadState.Phase.IDLE -> {
                downloading = false
                binding.boxActions.visibility = View.GONE
                binding.progressBar.alpha = 1f
            }

            DownloadState.Phase.RUNNING -> {
                downloading = true
                showProgress()
                binding.boxActions.visibility = View.VISIBLE
                binding.btnPause.isEnabled = true
                binding.btnPause.text = "暂停"
                binding.progressBar.alpha = 1f
                if (state.total > 0) {
                    if (binding.progressBar.isIndeterminate) binding.progressBar.isIndeterminate = false
                    binding.progressBar.setProgressCompat(state.fraction, true)
                    binding.tvProgress.text = progressLine(state)
                } else {
                    if (!binding.progressBar.isIndeterminate) binding.progressBar.isIndeterminate = true
                    binding.tvProgress.text = state.text.ifBlank {
                        "已下载 ${DownloadState.formatBytes(state.done)}"
                    }
                }
            }

            DownloadState.Phase.PAUSING -> {
                downloading = true
                showProgress()
                binding.boxActions.visibility = View.VISIBLE
                binding.btnPause.isEnabled = false
                binding.btnPause.text = "暂停中…"
                binding.progressBar.alpha = 0.55f
                if (!binding.progressBar.isIndeterminate) {
                    binding.progressBar.setProgressCompat(state.fraction, true)
                }
                binding.tvProgress.text = "正在暂停…"
            }

            DownloadState.Phase.PAUSED -> {
                downloading = true
                showProgress()
                binding.boxActions.visibility = View.VISIBLE
                binding.btnPause.isEnabled = true
                binding.btnPause.text = "继续"
                binding.progressBar.alpha = 0.55f
                if (!binding.progressBar.isIndeterminate) {
                    binding.progressBar.setProgressCompat(state.fraction, false)
                }
                binding.tvProgress.text = state.text.ifBlank { progressLine(state) }
            }

            DownloadState.Phase.DONE -> {
                downloading = false
                showProgress()
                binding.boxActions.visibility = View.GONE
                binding.progressBar.alpha = 1f
                if (binding.progressBar.isIndeterminate) binding.progressBar.isIndeterminate = false
                binding.progressBar.setProgressCompat(100, true)
                binding.tvProgress.text = state.text
                restoreDownloadButton()
                if (lastPhase != DownloadState.Phase.DONE) toast("下载完成")
            }

            DownloadState.Phase.FAILED, DownloadState.Phase.CANCELLED -> {
                downloading = false
                showProgress()
                binding.boxActions.visibility = View.GONE
                binding.progressBar.alpha = 0.4f
                if (binding.progressBar.isIndeterminate) binding.progressBar.isIndeterminate = false
                binding.tvProgress.text = state.text
                restoreDownloadButton()
                if (lastPhase != state.phase) toast(humanize(state.text))
            }
        }
        lastPhase = state.phase
        updateControls()
    }

    private fun showProgress() {
        binding.boxProgress.visibility = View.VISIBLE
    }

    /** 一行显示：百分比 · 已下/总量 · 速度 · 剩余时间 */
    private fun progressLine(state: DownloadState.Snapshot): String {
        val sb = StringBuilder()
        sb.append(state.fraction).append("%")
        sb.append("   ").append(DownloadState.formatBytes(state.done))
        sb.append(" / ").append(DownloadState.formatBytes(state.total))
        val speed = DownloadState.formatSpeed(state.speed)
        if (speed.isNotEmpty()) sb.append(" · ").append(speed)
        val eta = DownloadState.formatEta(state.etaSeconds)
        if (eta.isNotEmpty()) sb.append(" · 剩余 ").append(eta)
        return sb.toString()
    }

    private fun restoreDownloadButton() {
        binding.btnDownload.text = if (currentInfo?.isImagePost == true) {
            "保存 ${currentInfo!!.imageUrls.size} 张图片"
        } else {
            "下载"
        }
    }

    private fun updateControls() {
        val hasInput = binding.etInput.text?.isNotEmpty() == true
        binding.btnPaste.isEnabled = !busy
        binding.btnParse.isEnabled = !busy
        // 下载中仍保持可点：点了会 toast 提示「先取消再清空」，比直接置灰更好懂
        binding.btnClear.isEnabled = !busy && (hasInput || currentInfo != null)
        binding.btnDir.isEnabled = !busy && !downloading
        // 下载中禁用「下载」按钮：取消有独立按钮，避免连点误触
        binding.btnDownload.isEnabled = !busy && !downloading && currentInfo != null
        binding.btnCancel.isEnabled = downloading
        binding.btnCancel.text = "取消"
    }

    // ------------------------------------------------------------ 输入

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
        if (text.isEmpty()) return
        binding.etInput.setText(text)
        doParse(text)
    }

    private fun pasteFromClipboard() {
        val cm = getSystemService(ClipboardManager::class.java)
        val text = cm?.primaryClip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)
            ?.coerceToText(this)
            ?.toString()
            ?.trim()
        if (text.isNullOrEmpty()) {
            toast("剪贴板是空的")
            return
        }
        binding.etInput.setText(text)
        doParse(text)
    }

    /**
     * 一键清空：输入框 + 结果卡片 + 进度区一起复位。
     * 下载/暂停中不允许清空（否则会让人以为文件没了），先取消再清。
     */
    private fun clearInput() {
        if (downloading) {
            toast("正在下载，先点「取消」再清空")
            return
        }
        if (busy) return
        binding.etInput.setText("")
        currentInfo = null
        binding.cardResult.visibility = View.GONE
        binding.ivCover.setImageDrawable(null)
        binding.boxProgress.visibility = View.GONE
        binding.boxActions.visibility = View.GONE
        binding.progressBar.isIndeterminate = false
        binding.progressBar.setProgressCompat(0, false)
        binding.progressBar.alpha = 1f
        binding.tvProgress.text = ""
        // 已结束（完成/失败/取消）的残留状态一起清掉，避免旋转屏后又冒出来
        if (!DownloadState.isBusy) {
            DownloadState.attachInfo(null)
            DownloadState.reset()
        }
        lastPhase = DownloadState.Phase.IDLE
        // 收起键盘，回到干净的初始态
        runCatching {
            getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                ?.hideSoftInputFromWindow(binding.etInput.windowToken, 0)
            binding.etInput.clearFocus()
        }
        updateControls()
    }

    // ------------------------------------------------------------ 解析

    private fun doParse(raw: String) {
        if (busy) return
        if (downloading) {
            toast("正在下载，先取消再解析")
            return
        }
        val text = raw.trim()
        if (text.isEmpty()) {
            toast("先粘贴分享链接")
            return
        }
        busy = true
        updateControls()
        currentInfo = null
        binding.cardResult.visibility = View.GONE
        binding.boxProgress.visibility = View.VISIBLE
        binding.progressBar.isIndeterminate = true
        binding.tvProgress.text = "正在解析…"

        lifecycleScope.launch {
            try {
                val info = DouyinParser.parse(this@MainActivity, text)
                currentInfo = info
                showResult(info)
                binding.boxProgress.visibility = View.GONE
            } catch (e: Exception) {
                binding.boxProgress.visibility = View.GONE
                toast(humanize(e.message.orEmpty()))
            } finally {
                busy = false
                updateControls()
            }
        }
    }

    private fun showResult(info: VideoInfo, scroll: Boolean = true) {
        binding.cardResult.visibility = View.VISIBLE
        binding.tvTitle.text = info.title
        binding.tvAuthor.text = if (info.author.isBlank()) "" else "@${info.author}"

        val meta = buildList {
            if (info.isImagePost) {
                add("图文 · ${info.imageUrls.size} 张")
            } else {
                add("视频")
                if (info.durationText.isNotBlank()) add(info.durationText)
            }
        }.joinToString(" · ")
        binding.tvMeta.text = meta

        restoreDownloadButton()

        binding.ivCover.setImageDrawable(null)
        val cover = info.coverUrl
        if (cover != null) {
            lifecycleScope.launch {
                val bitmap = withContext(Dispatchers.IO) {
                    runCatching {
                        val conn = Http.openStream(cover, mapOf("Referer" to "https://www.douyin.com/"))
                        val bytes = conn.inputStream.use { it.readBytes() }
                        decodeSampled(bytes, 1080)
                    }.getOrNull()
                }
                bitmap?.let { binding.ivCover.setImageBitmap(it) }
            }
        }

        if (scroll) {
            binding.cardResult.post {
                binding.rootScroll.smoothScrollTo(0, binding.cardResult.top)
            }
        }
    }

    /** 封面按需降采样，避免超大图把内存顶爆 */
    private fun decodeSampled(bytes: ByteArray, maxSide: Int): android.graphics.Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        var longest = maxOf(bounds.outWidth, bounds.outHeight)
        if (longest <= 0) return null
        while (longest / sample > maxSide * 2) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = android.graphics.Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    // ------------------------------------------------------------ 下载

    /** 只负责开始下载；取消 / 暂停都在进度区的独立按钮上，避免误触 */
    private fun onDownloadClick() {
        val info = currentInfo ?: return
        if (busy || downloading) return
        ensureBackgroundAllowed()
        DownloadState.reset()
        // 清掉上一次残留的进度条，避免一进去就是满格
        binding.boxProgress.visibility = View.VISIBLE
        binding.boxActions.visibility = View.VISIBLE
        binding.btnPause.isEnabled = false
        binding.btnPause.text = "暂停"
        binding.progressBar.alpha = 1f
        if (binding.progressBar.isIndeterminate) binding.progressBar.isIndeterminate = false
        binding.progressBar.setProgressCompat(0, false)
        binding.tvProgress.text = "准备下载…"
        DownloadService.start(this, info)
    }

    // ------------------------------------------------------------ 杂项

    /**
     * 关屏 / 切后台时，三星和国产 ROM 的省电策略会直接停掉前台服务，
     * 表现就是「一关屏下载就断」。引导用户把本应用加入省电白名单。
     */
    private fun ensureBackgroundAllowed() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val pm = getSystemService(PowerManager::class.java) ?: return
        if (runCatching { pm.isIgnoringBatteryOptimizations(packageName) }.getOrDefault(false)) return
        if (Prefs.isBgAsked(this)) return
        Prefs.setBgAsked(this)
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("允许后台运行")
            .setMessage("关屏或切到别的 App 时，系统可能停掉下载。允许本应用后台运行后，大文件才能稳定下完（中断了也能续传）。")
            .setPositiveButton("去允许") { _, _ ->
                runCatching {
                    startActivity(
                        Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            android.net.Uri.parse("package:$packageName")
                        )
                    )
                }.onFailure { toast("打开设置失败，请在系统设置里允许后台运行") }
            }
            .setNegativeButton("以后再说", null)
            .show()
    }

    private fun updateDirLabel() {
        binding.tvDir.text = Prefs.downloadLabel(this)
    }

    private fun formatSize(bytes: Long): String {
        if (bytes <= 0) return "0 B"
        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0
        return when {
            gb >= 1 -> String.format(Locale.US, "%.2f GB", gb)
            mb >= 1 -> String.format(Locale.US, "%.1f MB", mb)
            kb >= 1 -> String.format(Locale.US, "%.0f KB", kb)
            else -> "$bytes B"
        }
    }

    private fun humanize(msg: String): String {
        return when {
            msg.contains("Unable to resolve host", true) ||
                msg.contains("UnknownHost", true) -> "网络连不上，检查一下网络"
            msg.contains("timeout", true) || msg.contains("timed out", true) -> "请求超时，再试一次"
            msg.contains("SSL", true) || msg.contains("handshake", true) -> "网络连接异常，换个网络试试"
            msg.isBlank() -> "出错了，重试一下"
            else -> msg
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
