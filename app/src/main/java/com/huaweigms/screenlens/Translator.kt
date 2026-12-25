package com.huaweigms.screenlens

import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

data class TranslationResult(
    val translatedText: String,
    val detectedLang: String,
    val targetLang: String
)

object Translator {

    private val cache = ConcurrentHashMap<String, String>()
    private const val SKIP_MARKER = "__SKIP__"
    private val nonAlphaNum = Regex("""[^\p{L}\p{N}]""")
    private val leadingDecor = Regex("""^[\s•·\-–—»>►▸★☆|_]+""")
    private val trailingDecor = Regex("""[\s•·\-–—|_]+$""")
    private val multiSpace = Regex("""[ \t]+""")
    private val punctSpace = Regex("""([,;:!?])([^\s\d.,;:!?)"'»])""")
    private val sentenceCap = Regex("""([.!?]\s+)(\p{Ll})""")

    private val gameGlossaryRu = mapOf(
        "settings" to "Настройки",
        "more settings" to "Доп. настройки",
        "credits" to "Авторы",
        "privacy policy" to "Политика конфиденциальности",
        "terms of service" to "Условия использования",
        "parent's guide" to "Для родителей",
        "parents guide" to "Для родителей",
        "help and support" to "Помощь и поддержка",
        "help & support" to "Помощь и поддержка",
        "sound effects" to "Звуковые эффекты",
        "music" to "Музыка",
        "language" to "Язык",
        "english" to "Английский",
        "my profile" to "Мой профиль",
        "my clan" to "Мой клан",
        "clans" to "Кланы",
        "clan war" to "Клановая война",
        "join war" to "Вступить в войну",
        "clan chat..." to "Чат клана...",
        "clan chat" to "Чат клана",
        "social" to "Сообщество",
        "inbox" to "Входящие",
        "open" to "Открыть",
        "close" to "Закрыть",
        "manage" to "Управлять",
        "consent choices" to "Настройки согласия",
        "chest reward chances" to "Шансы наград из сундука",
        "battle" to "В бой",
        "build" to "Строить",
        "free" to "Бесплатно",
        "free!" to "Бесплатно!",
        "ended" to "Завершено",
        "shop" to "Магазин",
        "play" to "Играть",
        "start" to "Начать",
        "continue" to "Продолжить",
        "resume" to "Продолжить",
        "back" to "Назад",
        "next" to "Далее",
        "skip" to "Пропустить",
        "cancel" to "Отмена",
        "confirm" to "Подтвердить",
        "save" to "Сохранить",
        "load" to "Загрузить",
        "new game" to "Новая игра",
        "quit" to "Выход",
        "exit" to "Выход",
        "inventory" to "Инвентарь",
        "quests" to "Задания",
        "skills" to "Навыки",
        "upgrade" to "Улучшить",
        "pet upgrade" to "Улучшение питомца",
        "equip" to "Надеть",
        "claim" to "Забрать",
        "collect" to "Собрать",
        "boost" to "Ускорить",
        "member" to "Участник",
        "elder" to "Старейшина",
        "co-leader" to "Соруководитель",
        "leader" to "Глава",
        "donate" to "Пожертвовать",
        "request" to "Запросить",
        "train" to "Обучить",
        "online" to "Онлайн",
        "news" to "Новости",
        "events" to "События",
        "layout" to "Планировка",
        "achievements" to "Достижения",
        "controls" to "Управление",
        "graphics" to "Графика",
        "audio" to "Звук",
        "attack" to "Атака",
        "defense" to "Защита",
        "damage" to "Урон",
        "health" to "Здоровье"
    )

    fun putGameCache(originalText: String, targetLang: String, translated: String?) {
        val prepared = prepareForTranslation(originalText)
        if (prepared.isEmpty()) return
        if (cache.size > 1200) cache.clear()
        val key = "$targetLang:${prepared.lowercase()}"
        cache[key] = translated?.trim()?.takeIf { it.isNotEmpty() } ?: SKIP_MARKER
    }

    fun clearCache() {
        cache.clear()
    }

    fun looksLikeNicknameOrCode(text: String): Boolean {
        val s = text.trim()
        if (s.isEmpty() || s.contains(' ')) return false
        if (s.lowercase() in gameGlossaryRu) return false
        if (s.startsWith("#")) return true
        // Никнеймы с _, *, ! внутри слова или leet-цифрами (kotera_yta, knacn6o, z!One*LiDeR!)
        if (s.contains('_') || s.contains('*')) return true
        val innerBang = s.indexOf('!')
        if (innerBang in 1 until (s.length - 1)) return true
        val hasLetter = s.any { it.isLetter() }
        val hasDigit = s.any { it.isDigit() }
        if (hasLetter && hasDigit) return true
        // Рваный регистр вроде LiDeR, xXProXx
        var caseFlips = 0
        for (i in 1 until s.length) {
            if (s[i].isLetter() && s[i - 1].isLetter() && s[i].isUpperCase() != s[i - 1].isUpperCase()) {
                caseFlips++
            }
        }
        if (caseFlips >= 2 && s.length >= 4) return true
        return false
    }

    fun prepareForTranslation(raw: String): String {
        var s = leadingDecor.replace(raw.trim(), "")
        s = trailingDecor.replace(s, "")
            .replace(multiSpace, " ")
            .replace(punctSpace, "$1 $2")
            .trim()
        if (s.isEmpty()) return ""

        var upper = 0; var lower = 0
        for (ch in s) {
            if (ch.isLetter()) {
                if (ch.isUpperCase()) upper++ else if (ch.isLowerCase()) lower++
            }
        }
        val total = upper + lower
        if (total >= 4 && upper.toFloat() / total >= 0.85f) {
            s = toSentenceCase(s)
        } else if (isTitleCasePhrase(s)) {
            s = toSentenceCase(s)
        }
        return s
    }

    private fun isTitleCasePhrase(s: String): Boolean {
        val words = s.split(' ').filter { it.any { c -> c.isLetter() } }
        if (words.size < 2 || words.size > 6) return false
        val capCount = words.count { w ->
            val first = w.firstOrNull { it.isLetter() }
            first != null && first.isUpperCase() && w.any { it.isLowerCase() }
        }
        return capCount >= 2 && capCount.toFloat() / words.size >= 0.70f
    }

    private fun toSentenceCase(s: String): String {
        val lowered = s.lowercase()
        val firstIdx = lowered.indexOfFirst { it.isLetter() }
        val base = if (firstIdx >= 0) {
            lowered.substring(0, firstIdx) +
                lowered[firstIdx].uppercaseChar() +
                lowered.substring(firstIdx + 1)
        } else lowered
        return sentenceCap.replace(base) { m -> m.groupValues[1] + m.groupValues[2].uppercase() }
    }

    fun getCachedGameTranslation(text: String, targetLang: String): Pair<Boolean, String?> {
        val prepared = prepareForTranslation(text)
        if (prepared.isEmpty() || looksLikeNicknameOrCode(prepared)) return true to null
        if (targetLang.equals("ru", ignoreCase = true)) {
            gameGlossaryRu[prepared.lowercase()]?.let { return true to it }
            if (isPureRussian(prepared)) return true to null
        }
        val key = "$targetLang:${prepared.lowercase()}"
        val value = cache[key] ?: return false to null
        return true to (if (value == SKIP_MARKER) null else value)
    }

    fun translateGameBlock(text: String, targetLang: String): String? {
        val prepared = prepareForTranslation(text)
        if (prepared.isEmpty() || looksLikeNicknameOrCode(prepared)) return null
        if (cache.size > 1200) cache.clear()

        if (targetLang.equals("ru", ignoreCase = true)) {
            gameGlossaryRu[prepared.lowercase()]?.let { return it }
            if (isPureRussian(prepared)) {
                cache["$targetLang:${prepared.lowercase()}"] = SKIP_MARKER
                return null
            }
        }

        val key = "$targetLang:${prepared.lowercase()}"
        cache[key]?.let { return if (it == SKIP_MARKER) null else it }

        val (translatedRaw, detected) = requestTranslation(prepared, targetLang)
        val translated = polishUiTranslation(prepared, translatedRaw)
        val sameLang = detected.isNotBlank() && (
            detected.equals(targetLang, ignoreCase = true) ||
                (detected.startsWith("zh", ignoreCase = true) && targetLang.startsWith("zh", ignoreCase = true))
            )
        val normSrc = normalizeForCompare(prepared)
        val normDst = normalizeForCompare(translated)

        if (sameLang || normDst.isEmpty() || normSrc == normDst) {
            cache[key] = SKIP_MARKER
            return null
        }
        cache[key] = translated
        return translated
    }

    private fun polishUiTranslation(src: String, dst: String): String {
        var t = dst.trim()
        if (t.isEmpty()) return ""
        val srcQuoted = src.startsWith("\"") || src.startsWith("«") || src.startsWith("'")
        if (!srcQuoted) {
            if ((t.startsWith("«") && t.endsWith("»")) ||
                (t.startsWith("\"") && t.endsWith("\"")) ||
                (t.startsWith("'") && t.endsWith("'"))
            ) {
                t = t.substring(1, t.length - 1).trim()
            }
        }
        val firstSrc = src.firstOrNull { it.isLetter() }
        val firstDstIdx = t.indexOfFirst { it.isLetter() }
        return if (firstSrc != null && firstSrc.isUpperCase() && firstDstIdx >= 0 && t[firstDstIdx].isLowerCase()) {
            t.substring(0, firstDstIdx) + t[firstDstIdx].uppercaseChar() + t.substring(firstDstIdx + 1)
        } else t
    }

    fun translate(text: String, targetLang: String, autoSwitchIfSame: Boolean = true): TranslationResult {
        val prepared = prepareForTranslation(text)
        if (prepared.isEmpty()) return TranslationResult("", "", targetLang)
        val (translated, detected) = requestTranslation(prepared, targetLang)
        val isSameLang = detected.isNotBlank() && (
            detected.equals(targetLang, ignoreCase = true) ||
                (detected.startsWith("zh", ignoreCase = true) && targetLang.startsWith("zh", ignoreCase = true))
            )
        if (autoSwitchIfSame && isSameLang) {
            val altTarget = if (targetLang.equals("ru", ignoreCase = true)) "en" else "ru"
            val (altTranslated, _) = requestTranslation(prepared, altTarget)
            return TranslationResult(altTranslated, detected, altTarget)
        }
        return TranslationResult(polishUiTranslation(prepared, translated), detected, targetLang)
    }

    fun translateBatchCached(texts: List<String>, targetLang: String): List<String> {
        return texts.map { raw ->
            try { translateGameBlock(raw, targetLang) ?: raw } catch (_: Exception) { raw }
        }
    }

    private fun isPureRussian(text: String): Boolean {
        var cyr = 0; var other = 0
        for (ch in text) {
            if (ch in "іїєґІЇЄҐ") return false
            when {
                ch in 'А'..'Я' || ch in 'а'..'я' || ch == 'Ё' || ch == 'ё' -> cyr++
                ch.isLetter() -> other++
            }
        }
        return cyr >= 3 && other == 0
    }

    private fun normalizeForCompare(s: String): String = nonAlphaNum.replace(s.lowercase(), "")

    private fun requestTranslation(cleaned: String, targetLang: String): Pair<String, String> {
        val encoded = URLEncoder.encode(cleaned, "UTF-8")
        val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=$targetLang&dt=t&q=$encoded"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 5000
            readTimeout = 7000
            setRequestProperty("User-Agent", "Mozilla/5.0")
        }
        return try {
            val code = conn.responseCode
            if (code !in 200..299) throw RuntimeException("HTTP $code")
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val root = JSONArray(body)
            val chunks = root.getJSONArray(0)
            val resultText = buildString {
                for (i in 0 until chunks.length()) {
                    val part = chunks.optJSONArray(i)?.optString(0)
                    if (!part.isNullOrEmpty() && part != "null") append(part)
                }
            }.trim()
            val detected = root.optString(2, "").trim()
            resultText to detected
        } finally {
            conn.disconnect()
        }
    }
}
