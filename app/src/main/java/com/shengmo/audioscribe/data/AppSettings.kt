package com.shengmo.audioscribe.data

import android.content.Context
import android.content.SharedPreferences
import com.shengmo.audioscribe.core.Lang
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** 应用设置（SharedPreferences + StateFlow 供 Compose 订阅）。 */
object AppSettings {
    private const val PREFS = "sm_settings"
    private const val KEY_THREADS = "threads"
    private const val KEY_SRT_CHARS = "srt_chars"
    private const val KEY_DEFAULT_ENGINE = "default_engine"
    private const val KEY_LANG = "lang"

    @Volatile
    private var prefs: SharedPreferences? = null

    private val _threads = MutableStateFlow(3)
    val threads: StateFlow<Int> = _threads

    private val _srtChars = MutableStateFlow(30)
    val srtChars: StateFlow<Int> = _srtChars

    private val _defaultEngineId = MutableStateFlow("sensevoice-int8")
    val defaultEngineId: StateFlow<String> = _defaultEngineId

    private val _lang = MutableStateFlow(Lang.AUTO)
    val lang: StateFlow<Lang> = _lang

    fun init(context: Context) {
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        _threads.value = p.getInt(KEY_THREADS, 3).coerceIn(1, 4)
        _srtChars.value = p.getInt(KEY_SRT_CHARS, 30).let { nearestChars(it) }
        _defaultEngineId.value = p.getString(KEY_DEFAULT_ENGINE, "sensevoice-int8") ?: "sensevoice-int8"
        _lang.value = Lang.fromName(p.getString(KEY_LANG, Lang.AUTO.name))
    }

    fun setThreads(v: Int) {
        val vv = if (v >= 3) 3 else 2
        _threads.value = vv
        prefs?.edit()?.putInt(KEY_THREADS, vv)?.apply()
    }

    fun setSrtChars(v: Int) {
        val vv = nearestChars(v)
        _srtChars.value = vv
        prefs?.edit()?.putInt(KEY_SRT_CHARS, vv)?.apply()
    }

    private fun nearestChars(v: Int): Int = when {
        v <= 25 -> 25
        v >= 35 -> 35
        v >= 30 -> 30
        else -> 25
    }

    fun setDefaultEngineId(id: String) {
        _defaultEngineId.value = id
        prefs?.edit()?.putString(KEY_DEFAULT_ENGINE, id)?.apply()
    }

    fun setLang(lang: Lang) {
        _lang.value = lang
        prefs?.edit()?.putString(KEY_LANG, lang.name)?.apply()
    }
}
