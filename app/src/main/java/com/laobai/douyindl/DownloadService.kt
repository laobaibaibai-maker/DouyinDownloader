package com.laobai.douyindl

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.laobai.douyindl.model.VideoInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch

/**
 * 下载前台服务：传输跑在 service 里，切后台 / 锁屏都不会被系统回收。
 *
 * 状态机：IDLE → RUNNING ⇄ PAUSING / PAUSED → DONE / FAILED / CANCELLED
 * - 暂停：断开连接但保留已下载字节（不做任何清理），通知变「继续」
 * - 继续：重新起任务，按文件当前大小发 Range 续传
 * - 取消：删除未完成的文件 + 清掉续传记录
 */
class DownloadService : Service() {

    companion object {
        private const val CHANNEL_ID = "download"
        private const val NOTI_ID = 1001
        private const val EXTRA_INFO = "info"

        const val ACTION_START = "com.laobai.douyindl.action.START"
        const val ACTION_PAUSE = "com.laobai.douyindl.action.PAUSE"
        const val ACTION_RESUME = "com.laobai.douyindl.action.RESUME"
        const val ACTION_CANCEL = "com.laobai.douyindl.action.CANCEL"

        fun start(ctx: Context, info: VideoInfo) {
            val intent = Intent(ctx, DownloadService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_INFO, info)
            runCatching { ContextCompat.startForegroundService(ctx, intent) }
        }

        fun pause(ctx: Context) = send(ctx, ACTION_PAUSE)

        fun resume(ctx: Context) = send(ctx, ACTION_RESUME)

        fun cancel(ctx: Context) = send(ctx, ACTION_CANCEL)

        private fun send(ctx: Context, action: String) {
            val intent = Intent(ctx, DownloadService::class.java).setAction(action)
            val ok = runCatching { ctx.startService(intent) }.onFailure { e ->
                android.util.Log.w("DouyinDL", "startService($action) 失败: ${e.javaClass.simpleName} ${e.message}")
            }.isSuccess
            if (BuildConfig.DEBUG) android.util.Log.d("DouyinDL", "send($action) ok=$ok")
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null

    /**
     * 任务代次。取消 / 重新开始都会 +1，旧任务收尾时靠它判断
     * 「自己是不是已经被取代了」——否则旧任务的取消状态会盖掉新任务，
     * 表现就是点下载立刻变已取消。
     */
    private var generation = 0

    @Volatile
    private var currentInfo: VideoInfo? = null

    private var inForeground = false
    private var wakeLock: PowerManager.WakeLock? = null

    private val speedEstimator = SpeedEstimator()
    private var lastNotifiedAt = 0L
    private var lastPercent = -1

    /** UI 状态推送节流：读 128KB 就回调一次太密，会把主线程压满导致点击无响应 */
    private var lastEmitAt = 0L
    private var lastEmitPercent = -1

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (BuildConfig.DEBUG) {
            android.util.Log.d("DouyinDL", "onStartCommand action=${intent?.action}")
        }
        when (intent?.action) {
            ACTION_PAUSE -> requestPause()
            ACTION_RESUME -> requestResume()
            ACTION_CANCEL -> requestCancel()
            else -> {
                val info = intent?.getSerializableExtra(EXTRA_INFO) as? VideoInfo
                if (info == null) {
                    // 拿不到作品信息（系统重投空 Intent 之类）：只在确实没活干时才收摊，
                    // 否则会把正在跑的下载连带杀掉
                    android.util.Log.w("DouyinDL", "onStartCommand 空 Intent，在跑=${job?.isActive}")
                    if (job?.isActive != true) stopSelf()
                    return START_NOT_STICKY
                }
                beginNew(info)
            }
        }
        return START_NOT_STICKY
    }

    // ------------------------------------------------------------ 开始 / 暂停 / 继续 / 取消

    private fun beginNew(info: VideoInfo) {
        currentInfo = info
        DownloadState.attachInfo(info)
        Downloader.clearPause()
        Downloader.clearUserCancel()
        speedEstimator.reset(0L)
        resetThrottle()
        enterForeground(buildNotification("准备下载…", 0, 0, indeterminate = true, phase = Phase.RUNNING))
        DownloadState.start("准备下载…")
        acquireWakeLock()
        startJob(waitForPrev = true)
    }

    /** 节流计数随任务重置，否则新任务的第一次进度可能被旧计数压掉 */
    private fun resetThrottle() {
        lastNotifiedAt = 0L
        lastPercent = -1
        lastEmitAt = 0L
        lastEmitPercent = -1
    }

    private fun requestPause() {
        if (BuildConfig.DEBUG) {
            android.util.Log.d("DouyinDL", "requestPause phase=${DownloadState.current.phase}")
        }
        if (DownloadState.current.phase != DownloadState.Phase.RUNNING) return
        val snap = DownloadState.current
        DownloadState.pausing(snap.done, snap.total)
        notify(buildNotification("正在暂停…", snap.done, snap.total, indeterminate = false, phase = Phase.PAUSING))
        Downloader.requestPause() // 断开连接，writeStream 会抛 PauseException
    }

    private fun requestResume() {
        if (DownloadState.current.phase != DownloadState.Phase.PAUSED) return
        // 服务被系统停掉后重建时 currentInfo 是空的，用 DownloadState 里留的作品信息兜底
        val info = currentInfo ?: DownloadState.info
        if (info == null) return
        currentInfo = info
        Downloader.clearPause()
        Downloader.clearUserCancel()
        val snap = DownloadState.current
        speedEstimator.reset(snap.done)
        resetThrottle()
        enterForeground(buildNotification("继续下载…", snap.done, snap.total, false, Phase.RUNNING))
        DownloadState.progress(snap.done, snap.total, 0.0, -1L)
        acquireWakeLock()
        startJob(waitForPrev = true)
    }

    private fun requestCancel() {
        val gen = ++generation // 在途任务立刻作废
        Downloader.markUserCancel() // 标记「是用户取消」，才允许删文件
        val prev = job
        job = scope.launch {
            // 等旧任务彻底收尾（它自己会 rollback 掉自己的写入），再清理
            runCatching { prev?.cancelAndJoin() }
            if (gen != generation) return@launch // 期间用户又开始了新下载，别动
            discardPartial()
            DownloadState.cancelled("已取消下载，未完成的文件已清理")
            finishWith("已取消", "下载已取消")
        }
    }

    /**
     * 起一个新任务：先等上一个任务彻底退出再开工，
     * 否则两个任务会同时读写同一个文件，清理还会误删新文件。
     */
    private fun startJob(waitForPrev: Boolean) {
        val gen = ++generation
        val prev = job
        job = scope.launch {
            if (waitForPrev) runCatching { prev?.cancelAndJoin() }
            if (gen != generation) return@launch
            runDownload(gen)
        }
    }

    private suspend fun runDownload(gen: Int) {
        val info = currentInfo ?: return
        try {
            val result = Downloader.download(this@DownloadService, info) { done, total ->
                if (gen == generation) {
                    val speed = speedEstimator.sample(done)
                    val eta = if (total > 0 && speed > 0) ((total - done) / speed).toLong() else -1L
                    if (shouldEmit(done, total)) {
                        DownloadState.progress(done, total, speed, eta)
                        pushProgress(done, total, speed, eta)
                    }
                }
            }
            if (gen != generation) return
            val text = if (result.labels.size > 1) {
                "已保存 ${result.labels.size} 个文件到 ${Prefs.downloadLabel(this@DownloadService)}"
            } else {
                "已保存：${result.labels.firstOrNull().orEmpty()}"
            }
            DownloadState.done(result.labels, text)
            finishWith("下载完成", text, gen)
        } catch (e: Downloader.PauseException) {
            if (gen != generation) return
            val snap = DownloadState.current
            DownloadState.paused(snap.done, snap.total, "已暂停 · 已下载 ${DownloadState.formatBytes(snap.done)}")
            notify(
                buildNotification(
                    text = "已暂停 · ${DownloadState.formatBytes(snap.done)}",
                    done = snap.done,
                    total = snap.total,
                    indeterminate = false,
                    phase = Phase.PAUSED
                )
            )
            releaseWakeLock() // 挂起期间不需要 WakeLock
        } catch (e: CancellationException) {
            if (gen != generation) return
            if (Downloader.isUserCancel()) {
                discardPartial()
                DownloadState.cancelled("已取消下载，未完成的文件已清理")
                finishWith("已取消", "下载已取消", gen)
            } else {
                // 系统把服务停掉了 / 进程被回收：绝不能当成用户取消，保住已下载的字节
                val snap = DownloadState.current
                markInterrupted(snap)
            }
        } catch (e: Exception) {
            if (gen != generation) return
            val msg = e.message ?: "下载失败"
            val snap = DownloadState.current
            // 已经下了一部分：转成「可继续」而不是失败，别逼用户从头再下
            val hasPartial = snap.done > 0 &&
                Prefs.getPending(this@DownloadService, info.awemeId) != null
            if (hasPartial) {
                val text = "已中断 · 已保存 ${DownloadState.formatBytes(snap.done)} · 点「继续」接着下"
                DownloadState.paused(snap.done, snap.total, text)
                notify(
                    buildNotification(
                        text = "已中断 · ${DownloadState.formatBytes(snap.done)}",
                        done = snap.done,
                        total = snap.total,
                        indeterminate = false,
                        phase = Phase.PAUSED
                    )
                )
                releaseWakeLock()
            } else {
                DownloadState.failed(msg)
                finishWith("下载失败", msg, gen)
            }
        }
    }

    /**
     * 被动中断（系统停服务 / 关屏被限制后台 / 进程将回收）：
     * 保住已下载的字节，界面转成「已中断 · 可继续」，绝不删文件。
     */
    private fun markInterrupted(snap: DownloadState.Snapshot, stop: Boolean = true) {
        val done = snap.done
        android.util.Log.w("DouyinDL", "下载被动中断 done=${done}B total=${snap.total}B phase=${snap.phase}")
        if (done > 0) {
            DownloadState.paused(
                done,
                snap.total,
                "已中断 · 已保存 ${DownloadState.formatBytes(done)} · 点「继续」接着下"
            )
            notify(
                buildNotification(
                    text = "已中断 · ${DownloadState.formatBytes(done)} · 可继续",
                    done = done,
                    total = snap.total,
                    indeterminate = false,
                    phase = Phase.PAUSED
                )
            )
        } else {
            // 一个字节都没下，留着空的 pending 记录没意义
            discardPartial()
            DownloadState.failed("已中断 · 重新点「下载」重试")
        }
        releaseWakeLock()
        if (stop) stopSelf()
    }

    /** 删掉未完成的文件和续传记录 */
    private fun discardPartial() {
        val info = currentInfo ?: return
        val pending = Prefs.getPending(this, info.awemeId) ?: return
        runCatching { contentResolver.delete(pending.uri, null, null) }
        Prefs.clearPending(this, info.awemeId)
    }

    // ------------------------------------------------------------ 进度推送

    private enum class Phase { RUNNING, PAUSING, PAUSED }

    /**
     * 是否推送这一次进度：百分比变了且距上次 ≥150ms，或者刚开始 / 刚下完。
     * 不节流的话 128KB 一次回调 = 每秒几十次 UI 刷新，主线程被动画淹没，点击就失灵。
     */
    private fun shouldEmit(done: Long, total: Long): Boolean {
        val now = System.currentTimeMillis()
        val pct = if (total > 0) ((done * 100) / total).toInt() else -1
        val first = lastEmitAt == 0L
        val finished = total > 0 && done >= total
        if (!first && !finished && pct == lastEmitPercent && now - lastEmitAt < 150) return false
        if (!first && !finished && now - lastEmitAt < 100) return false
        lastEmitAt = now
        lastEmitPercent = pct
        return true
    }

    /** 通知栏节流：百分比变化或一定间隔才刷，省电省 IO */
    private fun pushProgress(done: Long, total: Long, speed: Double, eta: Long) {
        val now = System.currentTimeMillis()
        val pct = if (total > 0) ((done * 100) / total).toInt() else -1
        if (pct == lastPercent && now - lastNotifiedAt < 500) return
        if (now - lastNotifiedAt < 250) return
        lastPercent = pct
        lastNotifiedAt = now

        val text = buildString {
            if (total > 0) {
                append(DownloadState.formatBytes(done))
                append(" / ")
                append(DownloadState.formatBytes(total))
            } else {
                append("已下载 ")
                append(DownloadState.formatBytes(done))
            }
            val s = DownloadState.formatSpeed(speed)
            if (s.isNotEmpty()) {
                append(" · ")
                append(s)
            }
            if (eta > 0) {
                append(" · 剩余 ")
                append(DownloadState.formatEta(eta))
            }
        }
        notify(buildNotification(text, done, total, indeterminate = total <= 0, phase = Phase.RUNNING))
    }

    private fun finishWith(title: String, text: String, gen: Int = generation) {
        // 已经被新任务取代：只更新通知，绝不 stopSelf，否则会把新下载一起停掉
        if (gen != generation) return
        notify(
            NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notify)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(openAppIntent())
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .build()
        )
        inForeground = false
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
        releaseWakeLock()
        stopSelf()
    }

    override fun onDestroy() {
        val snap = DownloadState.current
        // 先无效化在途任务，避免回调把状态又刷回 RUNNING
        generation++
        scope.cancel()
        // 下载还在跑却被销毁（系统停服务 / 关屏限制后台 / 从最近任务划掉）：
        // 保住进度，别让界面显示成「已取消」
        if (snap.phase == DownloadState.Phase.RUNNING || snap.phase == DownloadState.Phase.PAUSING) {
            if (!Downloader.isUserCancel()) markInterrupted(snap, stop = false)
        }
        releaseWakeLock()
        super.onDestroy()
    }

    /** 用户从最近任务里把 App 划掉：服务继续跑，别跟着停 */
    override fun onTaskRemoved(rootIntent: Intent?) {
        android.util.Log.w("DouyinDL", "onTaskRemoved phase=${DownloadState.current.phase}")
        super.onTaskRemoved(rootIntent)
    }

    // ------------------------------------------------------------ 通知

    private fun createChannel() {
        val mgr = getSystemService(NotificationManager::class.java) ?: return
        if (mgr.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "视频下载",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "显示下载进度"
            setShowBadge(false)
            enableVibration(false)
        }
        mgr.createNotificationChannel(channel)
    }

    private fun buildNotification(
        text: String,
        done: Long,
        total: Long,
        indeterminate: Boolean,
        phase: Phase
    ): Notification {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(if (phase == Phase.PAUSED) "抖音视频下载 · 已暂停" else "抖音视频下载")
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent())
            .setPriority(NotificationCompat.PRIORITY_LOW)

        when (phase) {
            Phase.RUNNING -> {
                builder.setOngoing(true)
                builder.addAction(0, "暂停", actionIntent(ACTION_PAUSE, 1))
                builder.addAction(0, "取消", actionIntent(ACTION_CANCEL, 2))
            }
            Phase.PAUSING -> {
                builder.setOngoing(true)
                builder.addAction(0, "取消", actionIntent(ACTION_CANCEL, 2))
            }
            Phase.PAUSED -> {
                builder.setOngoing(false)
                builder.addAction(0, "继续", actionIntent(ACTION_RESUME, 3))
                builder.addAction(0, "取消", actionIntent(ACTION_CANCEL, 2))
            }
        }

        if (indeterminate) {
            builder.setProgress(0, 0, true)
        } else if (total > 0) {
            val pct = ((done * 100) / total).toInt().coerceIn(0, 100)
            builder.setProgress(100, pct, false)
        }
        return builder.build()
    }

    private fun actionIntent(action: String, requestCode: Int): PendingIntent = PendingIntent.getService(
        this,
        requestCode,
        Intent(this, DownloadService::class.java).setAction(action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        ),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun enterForeground(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTI_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTI_ID, notification)
        }
        inForeground = true
    }

    private fun notify(notification: Notification) {
        runCatching { NotificationManagerCompat.from(this).notify(NOTI_ID, notification) }
    }

    // ------------------------------------------------------------ WakeLock

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DouyinDL:download").apply {
            setReferenceCounted(false)
            runCatching { acquire(2 * 60 * 60 * 1000L) } // 2 小时上限，防止忘了释放
        }
    }

    private fun releaseWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    // ------------------------------------------------------------ 速度估计

    /** EMA 平滑，避免瞬时抖动让速度数字乱跳 */
    private class SpeedEstimator {
        private var lastBytes = 0L
        private var lastAt = 0L
        private var ema = 0.0

        @Synchronized
        fun reset(bytes: Long) {
            lastBytes = bytes
            lastAt = System.nanoTime()
            ema = 0.0
        }

        @Synchronized
        fun sample(bytes: Long, now: Long = System.nanoTime()): Double {
            val elapsed = (now - lastAt) / 1_000_000_000.0
            val delta = bytes - lastBytes
            if (elapsed < 0.2 || delta < 0L) return ema
            val instant = delta / elapsed
            ema = if (ema <= 0.0) instant else 0.3 * instant + 0.7 * ema
            lastBytes = bytes
            lastAt = now
            return ema.coerceAtLeast(0.0)
        }
    }
}
