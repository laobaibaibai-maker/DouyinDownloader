package com.laobai.douyindl

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.text.DecimalFormat

/**
 * 下载状态的单一来源。服务写、界面读，进程内共享。
 * 界面被回收重建后重新订阅即可恢复进度显示。
 */
object DownloadState {

    enum class Phase { IDLE, RUNNING, PAUSING, PAUSED, DONE, FAILED, CANCELLED }

    data class Snapshot(
        val phase: Phase = Phase.IDLE,
        val done: Long = 0L,
        val total: Long = 0L,
        /** 字节/秒，EMA 平滑后的下载速度 */
        val speed: Double = 0.0,
        /** 剩余秒数，-1 表示未知 */
        val etaSeconds: Long = -1L,
        val text: String = "",
        val labels: List<String> = emptyList()
    ) {
        val fraction: Int
            get() = if (total > 0) ((done * 100) / total).toInt().coerceIn(0, 100) else 0

        /** 任务还占着（下载中 / 暂停中 / 已暂停） */
        val isActive: Boolean
            get() = phase == Phase.RUNNING || phase == Phase.PAUSING || phase == Phase.PAUSED
    }

    private val _flow = MutableStateFlow(Snapshot())
    val flow: StateFlow<Snapshot> = _flow

    /**
     * 当前下载对应的作品。Activity 被系统回收重建后靠它恢复结果卡片，
     * 不然用户切后台回来会发现「进度在跑但卡片没了」。
     */
    @Volatile
    var info: com.laobai.douyindl.model.VideoInfo? = null
        private set

    fun attachInfo(value: com.laobai.douyindl.model.VideoInfo?) {
        info = value
    }

    val current: Snapshot get() = _flow.value
    val isRunning: Boolean get() = _flow.value.phase == Phase.RUNNING
    val isBusy: Boolean get() = _flow.value.isActive
    val isPaused: Boolean get() = _flow.value.phase == Phase.PAUSED

    fun reset() {
        _flow.value = Snapshot()
    }

    fun progress(done: Long, total: Long, speed: Double = 0.0, etaSeconds: Long = -1L) {
        val old = _flow.value
        _flow.value = old.copy(
            phase = Phase.RUNNING,
            done = done,
            total = total,
            speed = speed,
            etaSeconds = etaSeconds
        )
    }

    fun start(text: String) {
        _flow.value = Snapshot(phase = Phase.RUNNING, text = text)
    }

    fun pausing(done: Long, total: Long) {
        val old = _flow.value
        _flow.value = old.copy(phase = Phase.PAUSING, done = done, total = total, speed = 0.0, etaSeconds = -1L)
    }

    fun paused(done: Long, total: Long, text: String) {
        val old = _flow.value
        _flow.value = old.copy(
            phase = Phase.PAUSED,
            done = done,
            total = total,
            speed = 0.0,
            etaSeconds = -1L,
            text = text
        )
    }

    fun done(labels: List<String>, text: String) {
        val old = _flow.value
        _flow.value = old.copy(
            phase = Phase.DONE,
            done = if (old.total > 0) old.total else old.done,
            speed = 0.0,
            etaSeconds = 0L,
            text = text,
            labels = labels
        )
    }

    fun failed(text: String) {
        val old = _flow.value
        _flow.value = old.copy(phase = Phase.FAILED, speed = 0.0, etaSeconds = -1L, text = text)
    }

    fun cancelled(text: String) {
        val old = _flow.value
        _flow.value = old.copy(phase = Phase.CANCELLED, speed = 0.0, etaSeconds = -1L, text = text)
    }

    // ---------------------------------------------------------- 格式化

    fun formatBytes(bytes: Long): String {
        if (bytes < 0) return "--"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var unit = 0
        while (value >= 1024 && unit < units.lastIndex) {
            value /= 1024.0
            unit++
        }
        return DecimalFormat("0.##").format(value) + " " + units[unit]
    }

    fun formatSpeed(bytesPerSec: Double): String {
        if (bytesPerSec <= 0) return ""
        return formatBytes(bytesPerSec.toLong()) + "/s"
    }

    fun formatEta(seconds: Long): String {
        if (seconds < 0) return ""
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }
}
