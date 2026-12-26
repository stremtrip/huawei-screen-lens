package com.huaweigms.screenlens

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

object AiOnlineClient {

    private const val GROQ_URL = "https://api.groq.com/openai/v1/chat/completions"
    private val fenceRegex = Regex("""^```(?:json)?\s*|\s*```$""")

    fun translateBlocksBatch(
        items: List<Pair<Long, String>>,
        targetLang: String,
        prefs: Prefs
    ): Map<Long, String?>? {
        if (items.isEmpty() || !prefs.hasAiKey()) return null
        val targetName = Prefs.langLabel(targetLang)
        val inputJson = JSONObject()
        for ((id, txt) in items) inputJson.put(id.toString(), txt)

        val systemPrompt = """
Ты профессиональный локализатор мобильных игр. Переводи интерфейс, кнопки, описания и чат на язык: $targetName ($targetLang).
Правила:
1. Переводи естественно, точно и кратко (как в официальной локализации игр), чтобы текст аккуратно помещался в кнопки и карточки.
2. Исправляй мелкие опечатки OCR по смыслу.
3. НЕ переводи никнеймы игроков, названия кланов, теги (#ABC123), числа, таймеры, транслит и текст, который уже на языке $targetName — для таких ключей верни JSON null.
4. Верни СТРОГО валидный JSON-объект вида {"id": "перевод" или null} без пояснений и markdown.
        """.trim()

        val raw = callLlm(
            prefs = prefs,
            systemPrompt = systemPrompt,
            userText = "Переведи эти элементы игрового экрана:\n$inputJson",
            imageBase64 = null,
            timeoutMs = 8000,
            expectJson = true,
            maxTokens = 1200
        ) ?: return null

        return try {
            val cleaned = stripJsonFences(raw)
            val start = cleaned.indexOf('{')
            val end = cleaned.lastIndexOf('}')
            if (start < 0 || end <= start) return null
            val obj = JSONObject(cleaned.substring(start, end + 1))
            val out = HashMap<Long, String?>()
            for ((id, _) in items) {
                val k = id.toString()
                if (!obj.has(k) || obj.isNull(k)) {
                    out[id] = null
                } else {
                    val v = obj.optString(k, "").trim()
                    out[id] = if (v.isEmpty() || v.equals("null", ignoreCase = true)) null else v
                }
            }
            out
        } catch (_: Exception) {
            null
        }
    }

    fun translateSingleText(text: String, targetLang: String, prefs: Prefs): String? {
        if (text.isBlank() || !prefs.hasAiKey()) return null
        val targetName = Prefs.langLabel(targetLang)
        val systemPrompt = "Переведи текст на язык $targetName ($targetLang) естественно и точно. Верни только готовый перевод без комментариев."
        val raw = callLlm(prefs, systemPrompt, text, null, timeoutMs = 8500, expectJson = false, maxTokens = 1024) ?: return null
        return raw.trim().takeIf { it.isNotEmpty() }
    }

    fun recognizeAndTranslateImage(
        bitmap: Bitmap,
        targetLang: String,
        prefs: Prefs
    ): List<TextBlock>? {
        if (!prefs.hasAiKey()) return null
        val b64 = encodeBitmapJpeg(bitmap, maxSide = 1024, quality = 75)
        val targetName = Prefs.langLabel(targetLang)
        val prompt = """
Найди на скриншоте все иностранные текстовые элементы (кнопки, меню, диалоги, чат) для перевода на $targetName ($targetLang).
Пропусти никнеймы, теги (#...), числа, таймеры и текст уже на $targetName.
Верни СТРОГО JSON-массив: [{"box":[ymin,xmin,ymax,xmax],"orig":"исходный текст","tr":"краткий естественный перевод"}] (координаты 0..1000).
        """.trim()

        val raw = callLlm(
            prefs = prefs,
            systemPrompt = "Ты точный OCR и локализатор игр. Отвечай только валидным JSON-массивом.",
            userText = prompt,
            imageBase64 = b64,
            timeoutMs = 12000,
            expectJson = true,
            maxTokens = 1800
        ) ?: return null

        return try {
            val cleaned = stripJsonFences(raw)
            val start = cleaned.indexOf('[')
            val end = cleaned.lastIndexOf(']')
            if (start < 0 || end <= start) return null
            val arr = JSONArray(cleaned.substring(start, end + 1))
            val blocks = mutableListOf<TextBlock>()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val box = item.optJSONArray("box") ?: continue
                if (box.length() < 4) continue
                val tr = item.optString("tr", "").trim()
                val orig = item.optString("orig", "").trim()
                if (tr.isEmpty() || tr.equals("null", ignoreCase = true)) continue

                val y1 = (box.optInt(0) * bitmap.height / 1000).coerceIn(0, bitmap.height - 2)
                val x1 = (box.optInt(1) * bitmap.width / 1000).coerceIn(0, bitmap.width - 2)
                val y2 = (box.optInt(2) * bitmap.height / 1000).coerceIn(y1 + 2, bitmap.height)
                val x2 = (box.optInt(3) * bitmap.width / 1000).coerceIn(x1 + 2, bitmap.width)
                val rect = Rect(x1, y1, x2, y2)
                if (rect.width() < 10 || rect.height() < 8) continue
                val bg = OcrEngine.sampleMedianBackgroundColor(bitmap, rect)
                blocks.add(TextBlock(rect, orig.ifEmpty { tr }, bg, tr))
            }
            blocks
        } catch (_: Exception) {
            null
        }
    }

    fun recognizeCropVision(
        bitmap: Bitmap,
        targetLang: String,
        prefs: Prefs
    ): Pair<String, String>? {
        if (!prefs.hasAiKey()) return null
        val b64 = encodeBitmapJpeg(bitmap, maxSide = 1280, quality = 80)
        val targetName = Prefs.langLabel(targetLang)
        val prompt = """
Точно распознай весь текст на изображении и естественно переведи его на $targetName ($targetLang).
Если текст уже на $targetName, переведи на английский.
Верни СТРОГО JSON: {"orig":"распознанный текст","tr":"перевод"}.
        """.trim()

        val raw = callLlm(
            prefs = prefs,
            systemPrompt = "Ты точный OCR и переводчик. Отвечай только JSON.",
            userText = prompt,
            imageBase64 = b64,
            timeoutMs = 13000,
            expectJson = true,
            maxTokens = 1400
        ) ?: return null

        return try {
            val cleaned = stripJsonFences(raw)
            val start = cleaned.indexOf('{')
            val end = cleaned.lastIndexOf('}')
            if (start < 0 || end <= start) return null
            val obj = JSONObject(cleaned.substring(start, end + 1))
            val orig = obj.optString("orig", "").trim()
            val tr = obj.optString("tr", "").trim()
            if (orig.isEmpty() && tr.isEmpty()) null else (orig to tr)
        } catch (_: Exception) {
            null
        }
    }

    fun testConnection(prefs: Prefs): String {
        if (!prefs.hasAiKey()) return "Сначала вставь API-ключ"
        val t0 = SystemClock.uptimeMillis()
        val res = callLlm(prefs, "Ответь одним словом OK.", "Ping", null, timeoutMs = 8500, expectJson = false, maxTokens = 32)
        val ms = SystemClock.uptimeMillis() - t0
        return if (res != null) {
            "Готово! Ответ за ${ms} мс (${prefs.aiModel})"
        } else {
            "Ошибка подключения — проверь ключ, VPN и модель (${prefs.aiModel})"
        }
    }

    private fun callLlm(
        prefs: Prefs,
        systemPrompt: String,
        userText: String,
        imageBase64: String?,
        timeoutMs: Int,
        expectJson: Boolean,
        maxTokens: Int
    ): String? {
        return try {
            when (prefs.aiProvider) {
                "groq", "openai" -> callOpenAiCompat(prefs, systemPrompt, userText, imageBase64, timeoutMs, expectJson, maxTokens)
                else -> callGemini(prefs, systemPrompt, userText, imageBase64, timeoutMs, expectJson, maxTokens)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun buildGeminiThinkingConfig(model: String): JSONObject? {
        val m = model.lowercase()
        return when {
            m.contains("3.5-flash-lite") || m.contains("3.6-flash") || m.contains("3.1-flash-lite") ->
                JSONObject().put("thinkingLevel", "MINIMAL")
            m.contains("3.8-flash") || m.contains("3.7-flash") || m.contains("3.5-flash") || m.contains("gemini-4") ->
                JSONObject().put("thinkingLevel", "LOW")
            m.contains("2.5-flash") ->
                JSONObject().put("thinkingBudget", 0)
            else -> null
        }
    }

    private fun callGemini(
        prefs: Prefs,
        systemPrompt: String,
        userText: String,
        imageBase64: String?,
        timeoutMs: Int,
        expectJson: Boolean,
        maxTokens: Int
    ): String? {
        val model = prefs.aiModel.ifBlank { "gemini-3.5-flash-lite" }
        val key = prefs.aiApiKey.trim()
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$key"

        fun makePayload(includeThinking: Boolean): String {
            val parts = JSONArray()
            parts.put(JSONObject().put("text", userText))
            if (imageBase64 != null) {
                parts.put(
                    JSONObject().put(
                        "inline_data",
                        JSONObject().put("mime_type", "image/jpeg").put("data", imageBase64)
                    )
                )
            }
            val body = JSONObject()
                .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
                .put("contents", JSONArray().put(JSONObject().put("parts", parts)))
            val genCfg = JSONObject()
                .put("temperature", 0.1)
                .put("maxOutputTokens", maxTokens)
            if (expectJson && model.startsWith("gemini", ignoreCase = true)) {
                genCfg.put("responseMimeType", "application/json")
            }
            if (includeThinking) {
                buildGeminiThinkingConfig(model)?.let { genCfg.put("thinkingConfig", it) }
            }
            body.put("generationConfig", genCfg)
            return body.toString()
        }

        val (code, resp) = postJsonWithCode(url, makePayload(true), emptyMap(), timeoutMs)
        val finalResp = if (code == 400) {
            postJsonWithCode(url, makePayload(false), emptyMap(), timeoutMs).second
        } else resp
        if (finalResp == null) return null

        val root = JSONObject(finalResp)
        val candidates = root.optJSONArray("candidates") ?: return null
        if (candidates.length() == 0) return null
        val cParts = candidates.getJSONObject(0).optJSONObject("content")?.optJSONArray("parts") ?: return null
        return buildString {
            for (i in 0 until cParts.length()) {
                val p = cParts.optJSONObject(i) ?: continue
                if (p.optBoolean("thought", false)) continue
                val t = p.optString("text", "")
                if (t.isNotEmpty()) append(t)
            }
        }.trim().takeIf { it.isNotEmpty() }
    }

    private fun callOpenAiCompat(
        prefs: Prefs,
        systemPrompt: String,
        userText: String,
        imageBase64: String?,
        timeoutMs: Int,
        expectJson: Boolean,
        maxTokens: Int
    ): String? {
        val isGroq = prefs.aiProvider == "groq"
        val url = if (isGroq) GROQ_URL else prefs.aiBaseUrl.ifBlank { "https://openrouter.ai/api/v1/chat/completions" }
        val model = prefs.aiModel.ifBlank { if (isGroq) "qwen/qwen3.8-27b" else "google/gemini-3.5-flash-lite" }
        val key = prefs.aiApiKey.trim()

        fun makePayload(includeExtras: Boolean): String {
            val messages = JSONArray()
            messages.put(JSONObject().put("role", "system").put("content", systemPrompt))
            if (imageBase64 != null) {
                val content = JSONArray()
                content.put(JSONObject().put("type", "text").put("text", userText))
                content.put(
                    JSONObject().put("type", "image_url").put(
                        "image_url",
                        JSONObject().put("url", "data:image/jpeg;base64,$imageBase64")
                    )
                )
                messages.put(JSONObject().put("role", "user").put("content", content))
            } else {
                messages.put(JSONObject().put("role", "user").put("content", userText))
            }

            val body = JSONObject()
                .put("model", model)
                .put("temperature", 0.1)
                .put("max_tokens", maxTokens)
                .put("messages", messages)

            if (includeExtras) {
                if (model.contains("gpt-oss", ignoreCase = true)) {
                    body.put("reasoning_effort", "low")
                }
                if (expectJson && imageBase64 == null) {
                    body.put("response_format", JSONObject().put("type", "json_object"))
                }
            }
            return body.toString()
        }

        val headers = mapOf("Authorization" to "Bearer $key")
        val (code, resp) = postJsonWithCode(url, makePayload(true), headers, timeoutMs)
        val finalResp = if (code == 400) {
            postJsonWithCode(url, makePayload(false), headers, timeoutMs).second
        } else resp
        if (finalResp == null) return null

        val root = JSONObject(finalResp)
        val choices = root.optJSONArray("choices") ?: return null
        if (choices.length() == 0) return null
        return choices.getJSONObject(0).optJSONObject("message")?.optString("content", "")?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    private fun postJsonWithCode(
        urlStr: String,
        payload: String,
        headers: Map<String, String>,
        timeoutMs: Int
    ): Pair<Int, String?> {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            setRequestProperty("Connection", "keep-alive")
            for ((k, v) in headers) setRequestProperty(k, v)
        }
        return try {
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code !in 200..299) code to null
            else code to conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun encodeBitmapJpeg(src: Bitmap, maxSide: Int, quality: Int): String {
        val curMax = maxOf(src.width, src.height).coerceAtLeast(1)
        val bmp = if (curMax > maxSide) {
            val s = maxSide.toFloat() / curMax.toFloat()
            Bitmap.createScaledBitmap(
                src,
                (src.width * s).toInt().coerceAtLeast(1),
                (src.height * s).toInt().coerceAtLeast(1),
                true
            )
        } else src
        val baos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, quality, baos)
        if (bmp !== src) bmp.recycle()
        return Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
    }

    private fun stripJsonFences(s: String): String = fenceRegex.replace(s.trim(), "").trim()
}
