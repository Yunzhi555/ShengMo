package com.shengmo.audioscribe.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.shengmo.audioscribe.MainActivity
import com.shengmo.audioscribe.R
import com.shengmo.audioscribe.core.Lang
import com.shengmo.audioscribe.domain.TranscribeOutcome
import com.shengmo.audioscribe.domain.TranscribeRequest
import com.shengmo.audioscribe.domain.TranscribeResult
import com.shengmo.audioscribe.domain.TranscribeState
import com.shengmo.audioscribe.log.SmLog
import java.util.Locale

/**
 * 转写前台服务：只负责“保活 + 通知”，真正的转写任务交给进程级单例 [TranscribeRunner]。
 *
 * v1.0 闪退根因（红米 K70 / Android 16 / API 36）：
 *  - 旧实现在 API 34+ 用 `ServiceCompat.startForeground(..., FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING)`；
 *  - androidx.core 1.15.0 的 `ServiceCompat$Api34Impl` 会把类型按 `0x40000FFF` 掩码过滤，
 *    mediaProcessing（1 shl 13 = 0x2000）不在掩码里，被掩成 0（type none）；
 *  - Android 16 对 targetSdk 35 的应用禁止 FGS type none，主线程抛
 *    `InvalidForegroundServiceTypeException: Starting FGS with type none ... has been prohibited` → 进程崩溃。
 *
 * 现在的做法：
 *  - API 35+ 直接用平台三参 `Service.startForeground(id, notif, 1 shl 13)`，不经过 ServiceCompat 的掩码
 *    （编译期常量 `ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING` 同样是 0x2000）；
 *  - API 34 用 dataSync（mediaProcessing 是 API 35 才引入的类型）；
 *  - 每一步都 try/catch 并逐级降级，全部失败也只是没有前台通知，转写仍在应用内继续；
 *  - onStartCommand 整体 try/catch，任何异常都不会从主线程抛出导致崩溃。
 */
class TranscriptionService : Service() {

    companion object {
        const val ACTION_START = "com.shengmo.audioscribe.action.TRANSCRIBE_START"
        const val ACTION_CANCEL = "com.shengmo.audioscribe.action.TRANSCRIBE_CANCEL"
        const val CHANNEL_ID = "sm_transcription"

        /** ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING（API 35 引入）= 1 shl 13 = 0x2000。 */
        private const val FGS_TYPE_MEDIA_PROCESSING = 1 shl 13
        /** ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC（API 29 引入）= 1。 */
        private const val FGS_TYPE_DATA_SYNC = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC

        private const val EXTRA_URI = "uri"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_SIZE = "size"
        private const val EXTRA_LANG = "lang"
        private const val EXTRA_ENGINE = "engine"
        private const val EXTRA_SRT_CHARS = "srt_chars"
        private const val EXTRA_THREADS = "threads"

        private const val NOTIF_ID_PROGRESS = 1001
        private const val NOTIF_ID_DONE = 1002
        private const val NOTIF_ID_PROBLEM = 1003

        /** 用请求构造 START Intent。 */
        fun buildStartIntent(context: Context, req: TranscribeRequest): Intent =
            Intent(context, TranscriptionService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_URI, req.uri.toString())
                putExtra(EXTRA_NAME, req.fileName)
                putExtra(EXTRA_SIZE, req.sizeBytes)
                putExtra(EXTRA_LANG, req.lang.name)
                putExtra(EXTRA_ENGINE, req.engineId)
                putExtra(EXTRA_SRT_CHARS, req.srtChars)
                putExtra(EXTRA_THREADS, req.threads)
            }

        /** 启动前台服务执行转写（可能抛异常，调用方需 try/catch 并降级到 [TranscribeRunner.submit]）。 */
        fun start(context: Context, req: TranscribeRequest) {
            ContextCompat.startForegroundService(context, buildStartIntent(context, req))
        }

        /** 取消当前转写（服务通知按钮、首页取消都走这里）。 */
        fun cancel(context: Context) {
            runCatching { TranscribeRunner.cancel() }
            val intent = Intent(context, TranscriptionService::class.java).setAction(ACTION_CANCEL)
            runCatching { context.startService(intent) }
                .onFailure { SmLog.w("Service", "发送取消 Intent 失败（已直接取消任务）：${it.message}") }
        }
    }

    /** 当前是否已成功进入前台（决定进度/结束时是否需要更新/移除通知）。 */
    @Volatile
    private var foregroundOk = false

    private var lastNotifAt = 0L
    private var lastNotifPct = -1

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        runCatching { createChannel() }
            .onFailure { SmLog.e("Service", "创建通知渠道失败（不影响转写）", it) }
        SmLog.i("Service", "TranscriptionService 已创建")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return try {
            handleCommand(intent, startId)
        } catch (t: Throwable) {
            // 从 onStartCommand 抛出的异常会直接杀死进程，这里必须兜住
            SmLog.e("Service", "onStartCommand 处理异常（已捕获，不崩溃）", t)
            runCatching { stopSelf(startId) }
            START_NOT_STICKY
        }
    }

    private fun handleCommand(intent: Intent?, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                SmLog.w("Service", "收到取消请求，Runner 是否在运行=${TranscribeRunner.isRunning()}")
                TranscribeRunner.cancel()
                if (!TranscribeRunner.isRunning()) finishService()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val req = parseRequest(intent)
                if (req == null) {
                    SmLog.e("Service", "START 参数不完整，无法开始转写", null)
                    runCatching { stopSelf(startId) }
                    return START_NOT_STICKY
                }
                if (TranscribeRunner.isRunning()) {
                    SmLog.w("Service", "已有转写任务在进行，忽略本次 START")
                    return START_NOT_STICKY
                }
                SmLog.i("Service", "收到 START：${req.fileName}，Android API=${Build.VERSION.SDK_INT}")
                // 1) 先进入前台并展示进度通知（失败也不抛异常，只降级为无通知）
                foregroundOk = false
                lastNotifAt = 0L
                lastNotifPct = -1
                val initial = buildProgressNotification("准备中…", 0f, null, req.fileName)
                foregroundOk = startForegroundCompat(initial)
                if (!foregroundOk) {
                    // 没进入前台时系统要求 5 秒内必须 startForeground，否则会 ANR/杀服务；直接停掉服务自身，任务继续在应用内跑
                    SmLog.w("Service", "未能进入前台，停止服务壳（转写任务仍会继续执行，只是没有通知）")
                    runCatching { stopSelf(startId) }
                }
                // 2) 把任务交给进程级 Runner（异常全部在 Runner 内兜底并转成 TranscribeState.Error）
                val submitted = TranscribeRunner.submit(
                    context = applicationContext,
                    req = req,
                    onProgress = { st ->
                        if (foregroundOk) updateProgressNotification(st.stage, st.progress, st.etaMs, req.fileName)
                    },
                    onFinished = { outcome ->
                        // 3) 发结果通知并收尾
                        when (outcome) {
                            is TranscribeOutcome.Success -> notifyDone(outcome.result)
                            is TranscribeOutcome.Failure -> notifyProblem("转写失败", outcome.message, req.fileName)
                            TranscribeOutcome.Cancelled -> notifyProblem("转写已取消", req.fileName, null)
                            null -> notifyProblem("转写失败", "任务异常结束，请查看运行日志", req.fileName)
                        }
                        finishService()
                    },
                )
                if (!submitted) {
                    SmLog.w("Service", "Runner 拒绝提交（已有任务在跑）")
                    finishService()
                }
                return START_NOT_STICKY
            }
            else -> {
                runCatching { stopSelf(startId) }
                return START_NOT_STICKY
            }
        }
    }

    /**
     * Android 15+（API 35）前台服务超时回调（mediaProcessing/dataSync 有累计时长限制）。
     * 超时后系统会要求应用停止前台服务，这里取消任务并退出，避免被系统判定 ANR。
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        SmLog.w("Service", "前台服务超时（startId=$startId，fgsType=0x${Integer.toHexString(fgsType)}），取消转写并退出前台")
        runCatching { TranscribeRunner.cancel() }
        finishService()
        runCatching { stopSelf(startId) }
    }

    override fun onDestroy() {
        SmLog.i("Service", "TranscriptionService 销毁（foregroundOk=$foregroundOk）")
        super.onDestroy()
    }

    // ------------------------------------------------------------------ 参数

    private fun parseRequest(intent: Intent): TranscribeRequest? {
        val uri = intent.getStringExtra(EXTRA_URI)?.let { runCatching { Uri.parse(it) }.getOrNull() } ?: return null
        val name = intent.getStringExtra(EXTRA_NAME) ?: return null
        val engine = intent.getStringExtra(EXTRA_ENGINE) ?: return null
        return TranscribeRequest(
            uri = uri,
            fileName = name,
            sizeBytes = intent.getLongExtra(EXTRA_SIZE, 0L),
            lang = Lang.fromName(intent.getStringExtra(EXTRA_LANG)),
            engineId = engine,
            srtChars = intent.getIntExtra(EXTRA_SRT_CHARS, 30),
            threads = intent.getIntExtra(EXTRA_THREADS, 3),
        )
    }

    // ------------------------------------------------------------------ 前台类型

    /**
     * 尝试进入前台，按可用性逐级降级，任何一步失败都不抛出。
     * 返回 true 表示已成功 startForeground。
     */
    private fun startForegroundCompat(notification: Notification): Boolean {
        val sdk = Build.VERSION.SDK_INT
        val attempts = ArrayList<Pair<String, () -> Unit>>(4)
        if (sdk >= 35) {
            // 关键：绕开 ServiceCompat（其 0x40000FFF 掩码会把 0x2000 掩成 0），直接调用平台三参 API
            attempts += "mediaProcessing(0x2000)" to {
                startForeground(NOTIF_ID_PROGRESS, notification, FGS_TYPE_MEDIA_PROCESSING)
            }
        }
        if (sdk >= 34) {
            // API 34 及以上的降级/兜底：dataSync（清单已声明 mediaProcessing|dataSync，权限也已声明）
            attempts += "dataSync(平台API)" to {
                startForeground(NOTIF_ID_PROGRESS, notification, FGS_TYPE_DATA_SYNC)
            }
        }
        if (sdk >= 29) {
            attempts += "dataSync(ServiceCompat)" to {
                ServiceCompat.startForeground(this, NOTIF_ID_PROGRESS, notification, FGS_TYPE_DATA_SYNC)
            }
        } else {
            attempts += "startForeground(两参)" to {
                @Suppress("DEPRECATION")
                startForeground(NOTIF_ID_PROGRESS, notification)
            }
        }
        for ((label, block) in attempts) {
            try {
                block()
                SmLog.i("Service", "已进入前台：type=$label，API=$sdk")
                return true
            } catch (t: Throwable) {
                SmLog.e("Service", "startForeground 失败：type=$label，API=$sdk，尝试下一种方式", t)
            }
        }
        SmLog.e("Service", "所有 startForeground 方式均失败（API=$sdk），转写将在应用内继续，不展示通知", null)
        return false
    }

    private fun finishService() {
        foregroundOk = false
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
            .onFailure { SmLog.w("Service", "stopForeground 失败：${it.message}") }
        runCatching { stopSelf() }
    }

    // ------------------------------------------------------------------ 通知

    private fun createChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(CHANNEL_ID, "转写进度", NotificationManager.IMPORTANCE_LOW).apply {
            description = "显示离线音频转写的进度与结果"
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        nm.createNotificationChannel(channel)
        SmLog.d("Service", "已创建通知渠道 $CHANNEL_ID")
    }

    private fun contentIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun cancelIntent(): PendingIntent {
        val intent = Intent(this, TranscriptionService::class.java).setAction(ACTION_CANCEL)
        return PendingIntent.getService(this, 1, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun buildProgressNotification(stage: String, progress: Float, etaMs: Long?, title: String): Notification {
        val pct = (progress * 100).toInt().coerceIn(0, 100)
        val eta = etaMs?.let { "，剩余约 ${etaText(it)}" } ?: ""
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_shengmo)
            .setContentTitle("声墨正在转写")
            .setContentText("$title · $pct%")
            .setSubText(stage + eta)
            .setStyle(NotificationCompat.BigTextStyle().bigText("$stage$eta\n文件：$title · 已完成 $pct%"))
            .setProgress(100, pct, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(contentIntent())
            .addAction(0, "取消", cancelIntent())
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        return builder.build()
    }

    private fun updateProgressNotification(stage: String, progress: Float, etaMs: Long?, fileName: String) {
        try {
            val pct = (progress * 100).toInt().coerceIn(0, 100)
            val now = System.currentTimeMillis()
            if (pct == lastNotifPct && now - lastNotifAt < 300L) return
            if (pct == lastNotifPct && now - lastNotifAt < 1000L) return
            lastNotifAt = now
            lastNotifPct = pct
            val n = buildProgressNotification(stage, progress, etaMs, fileName)
            NotificationManagerCompat.from(this).notify(NOTIF_ID_PROGRESS, n)
        } catch (t: Throwable) {
            // 通知失败不能影响转写
            SmLog.w("Service", "更新进度通知失败（已忽略）：${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun notifyDone(result: TranscribeResult) {
        try {
            val text = "共 ${result.segments.size} 条 · 音频 ${fmtDuration(result.durationMs)} · 用时 ${fmtDuration(result.elapsedMs)}" +
                " · 打开 App 可复制或导出 TXT / SRT"
            val n = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_shengmo)
                .setContentTitle("转写完成：${result.fileName}")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(contentIntent())
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .build()
            NotificationManagerCompat.from(this).notify(NOTIF_ID_DONE, n)
        } catch (t: Throwable) {
            SmLog.w("Service", "发送完成通知失败（已忽略）：${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun notifyProblem(title: String, text: String, fileName: String?) {
        try {
            val n = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_shengmo)
                .setContentTitle(if (fileName.isNullOrBlank()) title else "$title：$fileName")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(contentIntent())
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .build()
            NotificationManagerCompat.from(this).notify(NOTIF_ID_PROBLEM, n)
        } catch (t: Throwable) {
            SmLog.w("Service", "发送结果通知失败（已忽略）：${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun etaText(ms: Long): String = when {
        ms < 1000L -> "不到 1 秒"
        ms < 60_000L -> "${(ms / 1000L).coerceAtLeast(1L)} 秒"
        else -> "${ms / 60_000L} 分 ${(ms % 60_000L) / 1000L} 秒"
    }

    private fun fmtDuration(ms: Long): String {
        val totalSec = ms / 1000L
        return if (totalSec >= 3600) {
            String.format(Locale.US, "%d:%02d:%02d", totalSec / 3600, (totalSec % 3600) / 60, totalSec % 60)
        } else {
            String.format(Locale.US, "%d:%02d", totalSec / 60, totalSec % 60)
        }
    }
}
