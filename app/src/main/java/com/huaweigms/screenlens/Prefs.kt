package com.huaweigms.screenlens

import android.content.Context

class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("screen_lens_prefs", Context.MODE_PRIVATE)

    var ocrLang: String
        get() = sp.getString("ocr_lang", "auto") ?: "auto"
        set(v) = sp.edit().putString("ocr_lang", v).apply()

    var targetLang: String
        get() = sp.getString("target_lang", "ru") ?: "ru"
        set(v) = sp.edit().putString("target_lang", v).apply()

    var autoTranslateOnRelease: Boolean
        get() = sp.getBoolean("auto_translate_release", true)
        set(v) = sp.edit().putBoolean("auto_translate_release", v).apply()

    var gameScanZone: Int
        get() = sp.getInt("game_scan_zone", 0)
        set(v) = sp.edit().putInt("game_scan_zone", v).apply()

    companion object {
        val ocrLanguages = listOf(
            "auto" to "Авто (Английский + Русский)",
            "eng" to "Только Английский (лучше для игр)",
            "latin" to "Европейские (DE, FR, ES, IT, TR...)",
            "jpn" to "Японский (日本語) + EN",
            "chi_sim" to "Китайский (中文) + EN",
            "kor" to "Корейский (한국어) + EN",
            "rus" to "Русский / Кириллица"
        )

        val targetLanguages = listOf(
            "ru" to "Русский",
            "en" to "English",
            "uk" to "Українська",
            "de" to "Deutsch",
            "es" to "Español",
            "fr" to "Français",
            "zh-CN" to "中文 (Китайский)",
            "ja" to "日本語 (Японский)",
            "ko" to "한국어 (Корейский)"
        )

        private val detectedLabels = mapOf(
            "ru" to "Русский", "en" to "Английский", "uk" to "Украинский",
            "be" to "Белорусский", "de" to "Немецкий", "es" to "Испанский",
            "fr" to "Французский", "it" to "Итальянский", "pt" to "Португальский",
            "pl" to "Польский", "tr" to "Турецкий", "cs" to "Чешский",
            "nl" to "Нидерландский", "zh-cn" to "Китайский", "zh-tw" to "Китайский",
            "ja" to "Японский", "ko" to "Корейский", "ar" to "Арабский"
        )

        fun ocrLangLabel(code: String): String = when (code) {
            "eng+rus" -> "Авто (Английский + Русский)"
            else -> ocrLanguages.firstOrNull { it.first == code }?.second ?: code
        }

        fun ocrShortTag(code: String): String = when (code) {
            "eng" -> "EN"
            "latin" -> "Евр"
            "jpn" -> "Яп"
            "chi_sim" -> "Кит"
            "kor" -> "Кор"
            "rus" -> "Рус"
            else -> "Авт"
        }

        fun langLabel(code: String): String {
            val lower = code.lowercase()
            return detectedLabels[lower]
                ?: targetLanguages.firstOrNull { it.first.equals(code, ignoreCase = true) }?.second
                ?: code.uppercase()
        }
    }
}
