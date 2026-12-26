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

    // Стиль наложения: 0 = Тёмная карточка, 1 = В цвет фона, 2 = Компактный
    var overlayStyle: Int
        get() = sp.getInt("overlay_style", 0)
        set(v) = sp.edit().putInt("overlay_style", v.coerceIn(0, 2)).apply()

    // Режим движка: "fast" (без ключа), "ai_text" (ML Kit + ИИ-перевод), "ai_vision" (Онлайн ИИ-зрение)
    var aiMode: String
        get() = sp.getString("ai_mode", "fast") ?: "fast"
        set(v) = sp.edit().putString("ai_mode", v).apply()

    // Провайдер: "gemini", "groq", "openai" (OpenRouter / DeepSeek / свой URL)
    var aiProvider: String
        get() = sp.getString("ai_provider", "gemini") ?: "gemini"
        set(v) = sp.edit().putString("ai_provider", v).apply()

    var aiApiKey: String
        get() = sp.getString("ai_api_key", "") ?: ""
        set(v) = sp.edit().putString("ai_api_key", v.trim()).apply()

    var aiModel: String
        get() = sp.getString("ai_model", "gemini-3.5-flash-lite") ?: "gemini-3.5-flash-lite"
        set(v) = sp.edit().putString("ai_model", v.trim()).apply()

    var aiBaseUrl: String
        get() = sp.getString("ai_base_url", "https://openrouter.ai/api/v1/chat/completions")
            ?: "https://openrouter.ai/api/v1/chat/completions"
        set(v) = sp.edit().putString("ai_base_url", v.trim()).apply()

    fun hasAiKey(): Boolean = aiApiKey.trim().isNotEmpty()

    companion object {
        val aiModes = listOf(
            "fast" to "Быстрый (ML Kit + Google, без ключа)",
            "ai_text" to "Гибрид ИИ (ML Kit + быстрая LLM — лучший баланс)",
            "ai_vision" to "Онлайн ИИ-Зрение (ИИ сам читает сложные шрифты)"
        )

        val aiProviders = listOf(
            "gemini" to "Google Gemini API (aistudio.google.com)",
            "groq" to "Groq LPU API — до 1000 ток/с (console.groq.com)",
            "openai" to "OpenAI-совместимый (OpenRouter / DeepSeek / свой URL)"
        )

        val geminiModelPresets = listOf(
            "gemini-3.5-flash-lite" to "Gemini 3.5 Flash-Lite (самая быстрая)",
            "gemini-3.6-flash" to "Gemini 3.6 Flash (быстрая и точная)",
            "gemini-3.8-flash" to "Gemini 3.8 Flash (мощная)",
            "gemini-4-hydrogen" to "Gemini 4 Hydrogen (новая универсальная)",
            "gemma-4-31b-it" to "Gemma 4 31B (без размышлений)"
        )

        val groqModelPresets = listOf(
            "qwen/qwen3.8-27b" to "Qwen 3.8 27B (450 ток/с — топ для русского)",
            "openai/gpt-oss-20b" to "GPT-OSS 20B (1000 ток/с — мгновенная)",
            "openai/gpt-oss-120b" to "GPT-OSS 120B (500 ток/с — мощная)"
        )

        val openRouterPresets = listOf(
            "google/gemini-3.5-flash-lite" to "OpenRouter: Gemini 3.5 Flash-Lite",
            "google/gemini-3.8-flash" to "OpenRouter: Gemini 3.8 Flash",
            "deepseek/deepseek-chat" to "OpenRouter: DeepSeek Chat"
        )

        val overlayStyles = listOf(
            0 to "Тёмная карточка (100% перекрытие оригинала)",
            1 to "В цвет фона (аккуратная плашка под интерфейс)",
            2 to "Компактный (минимум отступов, чёткий текст)"
        )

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

        fun aiModeLabel(code: String): String =
            aiModes.firstOrNull { it.first == code }?.second ?: aiModes.first().second

        fun aiModeShortTag(code: String): String = when (code) {
            "ai_text" -> "✨ИИ"
            "ai_vision" -> "👁ИИ"
            else -> "⚡Офл"
        }

        fun overlayStyleLabel(style: Int): String =
            overlayStyles.firstOrNull { it.first == style }?.second ?: overlayStyles.first().second

        fun overlayStyleShort(style: Int): String = when (style) {
            1 -> "В цвет"
            2 -> "Компакт"
            else -> "Карточка"
        }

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
