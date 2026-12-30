package com.shengmo.audioscribe

import android.app.Application
import com.shengmo.audioscribe.data.ApiSettings
import com.shengmo.audioscribe.data.AppSettings
import com.shengmo.audioscribe.data.model.EngineStore
import com.shengmo.audioscribe.data.model.ModelManager
import com.shengmo.audioscribe.domain.OutputFolder
import com.shengmo.audioscribe.domain.TranscribeUseCase
import com.shengmo.audioscribe.log.SmLog
import com.shengmo.audioscribe.log.SmLogAndroid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 应用入口：初始化顺序很重要——先日志（LogBootProvider 已提前初始化，这里幂等收尾并恢复上次崩溃信息），
 * 再设置/模型，最后后台释放内置模型。
 * 默认三件套（SenseVoice int8 + Silero VAD + LID）随 APK 释放到 filesDir/models，释放完成即可完全离线使用。
 */
class ShengMoApp : Application() {

    override fun onCreate() {
        super.onCreate()
        SmLogAndroid.init(this)
        SmLogAndroid.onAppStarted(this)
        SmLog.i("App", "声墨启动：versionName=${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}），包名=$packageName")
        AppSettings.init(this)
        ApiSettings.init(this)
        OutputFolder.init(this)
        ModelManager.init(this)
        EngineStore.init(this)
        TranscribeUseCase.reset()

        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            val t0 = System.currentTimeMillis()
            try {
                SmLog.i("App", "开始检查/释放内置模型…")
                ModelManager.ensureBundledReleased()
                ModelManager.scanImported()
                SmLog.i("App", "内置模型检查完成，耗时 ${System.currentTimeMillis() - t0} ms")
            } catch (t: Throwable) {
                SmLog.e("App", "释放内置模型失败", t)
            }
        }
    }
}
