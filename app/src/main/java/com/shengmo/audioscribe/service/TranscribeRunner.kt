package com.shengmo.audioscribe.service

import android.content.Context
import com.shengmo.audioscribe.domain.TranscribeOutcome
import com.shengmo.audioscribe.domain.TranscribeRequest
import com.shengmo.audioscribe.domain.TranscribeState
import com.shengmo.audioscribe.domain.TranscribeUseCase
import com.shengmo.audioscribe.log.SmLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * 转写任务执行器（进程级单例）。
 *
 * 为什么要把“任务执行”从 Service 里独立出来：
 *  - 前台服务只是“保活 + 通知”的壳，任何 FGS 相关的异常（类型被拒、权限、ROM 限制、通知失败）
 *    都只能影响通知展示，不能拖垮转写任务，更不能让进程崩溃；
 *  - 服务没起来 / 被系统拦截时，首页兜底逻辑仍可直接调用 [submit]，在应用内把转写跑完；
 *  - 任务本身在 Dispatchers.Default 上执行，所有异常都在这里兜底并转成 [TranscribeState.Error]。
 */
object TranscribeRunner {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var job: Job? = null

    fun isRunning(): Boolean = job?.isActive == true

    /**
     * 提交一次转写。已有任务在跑时返回 false（不重复启动）。
     *
     * @param onProgress 进度回调（在任务协程内、每次状态变为 Running 时回调；回调异常会被吞掉并记日志）
     * @param onFinished 结束回调（成功/失败/取消都会回调一次，outcome 为 null 表示异常结束）
     */
    fun submit(
        context: Context,
        req: TranscribeRequest,
        onProgress: ((TranscribeState.Running) -> Unit)? = null,
        onFinished: ((TranscribeOutcome?) -> Unit)? = null,
    ): Boolean {
        if (isRunning()) return false
        val app = context.applicationContext ?: context
        job = scope.launch {
            SmLog.i("Runner", "开始执行转写任务：${req.fileName}（${req.sizeBytes} 字节，engine=${req.engineId}，lang=${req.lang.label}）")
            var outcome: TranscribeOutcome? = null
            var progressJob: Job? = null
            try {
                if (onProgress != null) {
                    progressJob = launch {
                        TranscribeUseCase.state.collectLatest { st ->
                            if (st is TranscribeState.Running) {
                                try {
                                    onProgress(st)
                                } catch (t: Throwable) {
                                    SmLog.w("Runner", "进度回调异常（已忽略）：${t.javaClass.simpleName}: ${t.message}")
                                }
                            }
                        }
                    }
                }
                outcome = TranscribeUseCase.run(app, req)
            } catch (ce: CancellationException) {
                SmLog.w("Runner", "转写任务被取消")
                TranscribeUseCase.forceState(TranscribeState.Cancelled)
                outcome = TranscribeOutcome.Cancelled
            } catch (t: Throwable) {
                // 理论上 run() 内部已兜底；这里是最后一道防线，确保任何意外都不会变成进程崩溃
                SmLog.e("Runner", "转写任务出现未预期异常（已捕获，不崩溃）", t)
                TranscribeUseCase.forceState(TranscribeState.Error("转写失败：${t.message ?: t.javaClass.simpleName}"))
                outcome = TranscribeOutcome.Failure("转写失败：${t.message ?: t.javaClass.simpleName}")
            } finally {
                runCatching { progressJob?.cancel() }
                if (onFinished != null) {
                    runCatching { onFinished.invoke(outcome) }
                        .onFailure { SmLog.e("Runner", "任务结束回调异常", it) }
                }
                SmLog.i("Runner", "转写任务协程结束：outcome=${outcome?.javaClass?.simpleName ?: "null"}")
            }
        }
        return true
    }

    /** 取消当前任务（不抛异常）。 */
    fun cancel() {
        runCatching { job?.cancel() }
    }
}
