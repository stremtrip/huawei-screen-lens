package com.huaweigms.screenlens

import android.content.Context

class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("screen_lens_prefs", Context.MODE_PRIVATE)

    var ocrLang: String
        get() = sp.getString("ocr_lang", "eng") ?: "eng"
        set(v) = sp.edit().putString("ocr_lang", v).apply()

    var targetLang: String
        get() = sp.getString("target_lang", "ru") ?: "ru"
        set(v) = sp.edit().putString("target_lang", v).apply()

    companion object {
        val targetLanguages = listOf(
            "ru" to "Русский",
            "en" to "English",
            "uk" to "Українська",
            "de" to "Deutsch",
            "es" to "Español",
            "fr" to "Français",
            "zh-CN" to "中文 (Китайский)",
            "ja" to "日本語 (Японский)"
        )
        fun langLabel(code: String): String =
            targetLanguages.firstOrNull { it.first == code }?.second ?: code
    }
}
