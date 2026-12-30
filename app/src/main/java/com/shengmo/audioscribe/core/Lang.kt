package com.shengmo.audioscribe.core

/** 界面可选的识别语言。AUTO 时先用 LID 判定，再按判定结果识别。 */
enum class Lang(val label: String, val senseVoiceCode: String, val whisperCode: String) {
    AUTO("自动", "", ""),
    ZH("中文", "zh", "zh"),
    EN("英文", "en", "en"),
    JA("日语", "ja", "ja");

    companion object {
        /** 把 LID 返回的 "zh-CN"/"en"/"ja-JP" 等映射到界面语言。 */
        fun fromLidCode(code: String?): Lang? {
            val c = code?.trim()?.lowercase() ?: return null
            return when {
                c.startsWith("zh") -> ZH
                c.startsWith("en") -> EN
                c.startsWith("ja") -> JA
                else -> null
            }
        }

        fun fromName(name: String?): Lang = values().firstOrNull { it.name == name } ?: AUTO
    }
}
