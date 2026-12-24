package com.huaweigms.screenlens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class CropAndTranslateActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_IMAGE_PATH = "image_path"
        const val EXTRA_IMAGE_URI = "image_uri"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var activeJob: Job? = null
    private lateinit var prefs: Prefs
    private lateinit var ivPreview: ImageView
    private lateinit var cropOverlay: CropOverlayView
    private lateinit var cardResult: View
    private lateinit var progressOcr: View
    private lateinit var tvResultStatus: TextView
    private lateinit var btnChangeLang: TextView
    private lateinit var btnToggleAuto: MaterialButton
    private lateinit var btnToggleAr: MaterialButton
    private lateinit var etOriginal: EditText
    private lateinit var etTranslated: EditText
    private lateinit var btnTranslate: MaterialButton

    private var sourceBitmap: Bitmap? = null
    private var arMode = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_crop)
        prefs = Prefs(this)

        ivPreview = findViewById(R.id.ivPreview)
        cropOverlay = findViewById(R.id.cropOverlay)
        cardResult = findViewById(R.id.cardResult)
        progressOcr = findViewById(R.id.progressOcr)
        tvResultStatus = findViewById(R.id.tvResultStatus)
        btnChangeLang = findViewById(R.id.btnChangeLang)
        btnToggleAuto = findViewById(R.id.btnToggleAuto)
        btnToggleAr = findViewById(R.id.btnToggleAr)
        etOriginal = findViewById(R.id.etOriginal)
        etTranslated = findViewById(R.id.etTranslated)
        btnTranslate = findViewById(R.id.btnTranslate)

        updateLangChip()
        updateAutoButton()
        updateArButton()

        sourceBitmap = loadIncomingBitmap()
        if (sourceBitmap == null) {
            Toast.makeText(this, "Не удалось загрузить изображение", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        ivPreview.setImageBitmap(sourceBitmap)

        cropOverlay.onSelectionFinished = {
            if (prefs.autoTranslateOnRelease) runOcrAndTranslate()
        }

        btnToggleAuto.setOnClickListener {
            prefs.autoTranslateOnRelease = !prefs.autoTranslateOnRelease
            updateAutoButton()
        }

        btnToggleAr.setOnClickListener {
            arMode = !arMode
            updateArButton()
            if (arMode) {
                cardResult.visibility = View.GONE
                runArOverlayTranslation()
            } else {
                cropOverlay.showArOverlay = false
            }
        }

        findViewById<MaterialButton>(R.id.btnSelectAll).setOnClickListener { cropOverlay.selectAll() }
        findViewById<MaterialButton>(R.id.btnClose).setOnClickListener { finish() }
        findViewById<TextView>(R.id.btnHideResult).setOnClickListener { cardResult.visibility = View.GONE }

        btnTranslate.setOnClickListener {
            if (arMode) runArOverlayTranslation() else runOcrAndTranslate()
        }

        btnChangeLang.setOnClickListener {
            val names = Prefs.targetLanguages.map { it.second }.toTypedArray()
            MaterialAlertDialogBuilder(this)
                .setTitle("Перевести на язык")
                .setItems(names) { _, which ->
                    prefs.targetLang = Prefs.targetLanguages[which].first
                    updateLangChip()
                    val text = etOriginal.text.toString().trim()
                    if (text.isNotEmpty()) translateExistingText(text, autoSwitchIfSame = false)
                }.show()
        }

        findViewById<MaterialButton>(R.id.btnRetranslate).setOnClickListener {
            val text = etOriginal.text.toString().trim()
            if (text.isNotEmpty()) translateExistingText(text, autoSwitchIfSame = true)
        }
        findViewById<MaterialButton>(R.id.btnCopyTranslated).setOnClickListener {
            copyText(etTranslated.text.toString(), "Перевод скопирован")
        }
        findViewById<MaterialButton>(R.id.btnCopyOriginal).setOnClickListener {
            copyText(etOriginal.text.toString(), "Оригинал скопирован")
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
        sourceBitmap?.recycle()
    }

    private fun updateLangChip() { btnChangeLang.text = "→ ${Prefs.langLabel(prefs.targetLang)}" }

    private fun updateAutoButton() {
        if (prefs.autoTranslateOnRelease) {
            btnToggleAuto.text = "Авто ✓"
            btnToggleAuto.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#00D2FF"))
            btnToggleAuto.setTextColor(Color.parseColor("#0B1020"))
        } else {
            btnToggleAuto.text = "Авто"
            btnToggleAuto.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#252C44"))
            btnToggleAuto.setTextColor(Color.WHITE)
        }
    }

    private fun updateArButton() {
        if (arMode) {
            btnToggleAr.text = "Поверх ✓"
            btnToggleAr.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#7C4DFF"))
        } else {
            btnToggleAr.text = "Поверх"
            btnToggleAr.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#252C44"))
        }
    }

    private fun ocrLangLabel(code: String): String = when (code) {
        "eng" -> "Латиница"; "rus" -> "Кириллица"; "eng+rus" -> "Смешанный"; else -> code
    }

    private fun loadIncomingBitmap(): Bitmap? {
        val path = intent.getStringExtra(EXTRA_IMAGE_PATH)
        if (!path.isNullOrBlank()) return BitmapFactory.decodeFile(path)
        val uri: Uri? = when {
            intent.action == Intent.ACTION_SEND -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            intent.hasExtra(EXTRA_IMAGE_URI) -> Uri.parse(intent.getStringExtra(EXTRA_IMAGE_URI))
            else -> null
        }
        return uri?.let {
            try {
                contentResolver.openInputStream(it)?.use { stream ->
                    val raw = BitmapFactory.decodeStream(stream) ?: return null
                    if (raw.width > 2200 || raw.height > 2200) {
                        val ratio = 2200f / maxOf(raw.width, raw.height)
                        Bitmap.createScaledBitmap(raw, (raw.width * ratio).toInt(), (raw.height * ratio).toInt(), true).also { raw.recycle() }
                    } else raw
                }
            } catch (_: Exception) { null }
        }
    }

    private fun cropSelectedRectAndBitmap(): Pair<Rect, Bitmap>? {
        val bmp = sourceBitmap ?: return null
        val inv = Matrix()
        if (!ivPreview.imageMatrix.invert(inv)) return Rect(0, 0, bmp.width, bmp.height) to bmp
        val mapped = RectF(cropOverlay.selection)
        inv.mapRect(mapped)
        val left = mapped.left.toInt().coerceIn(0, bmp.width - 1)
        val top = mapped.top.toInt().coerceIn(0, bmp.height - 1)
        val right = mapped.right.toInt().coerceIn(left + 1, bmp.width)
        val bottom = mapped.bottom.toInt().coerceIn(top + 1, bmp.height)
        return Rect(left, top, right, bottom) to Bitmap.createBitmap(bmp, left, top, right - left, bottom - top)
    }

    private fun runArOverlayTranslation() {
        val (rect, cropped) = cropSelectedRectAndBitmap() ?: return
        activeJob?.cancel()
        btnTranslate.isEnabled = false
        btnTranslate.text = "Перевожу поверх картинки..."
        activeJob = scope.launch {
            try {
                val blocks = withContext(Dispatchers.IO) {
                    try {
                        val found = OcrEngine.recognizeBlocks(this@CropAndTranslateActivity, cropped, prefs.ocrLang, fastMode = false, onlyEnglish = false)
                        val translated = Translator.translateBatchCached(found.map { it.originalText }, prefs.targetLang)
                        found.forEachIndexed { idx, b -> b.translatedText = translated.getOrElse(idx) { b.originalText } }
                        found
                    } finally {
                        if (cropped !== sourceBitmap) cropped.recycle()
                    }
                }
                if (blocks.isEmpty()) {
                    Toast.makeText(this@CropAndTranslateActivity, "Текст в области не найден", Toast.LENGTH_SHORT).show()
                } else {
                    cropOverlay.setArOverlayData(blocks, rect.left, rect.top, ivPreview.imageMatrix)
                    cropOverlay.showArOverlay = true
                }
            } catch (e: Exception) {
                Toast.makeText(this@CropAndTranslateActivity, "Ошибка: ${e.message}", Toast.LENGTH_SHORT).show()
            } finally {
                btnTranslate.isEnabled = true
                btnTranslate.text = "Распознать и перевести область"
            }
        }
    }

    private fun runOcrAndTranslate() {
        if (arMode) { runArOverlayTranslation(); return }
        val (_, cropped) = cropSelectedRectAndBitmap() ?: return
        activeJob?.cancel()
        cardResult.visibility = View.VISIBLE
        progressOcr.visibility = View.VISIBLE
        btnTranslate.isEnabled = false
        tvResultStatus.text = if (prefs.ocrLang == "auto") "Автоопределение языка и OCR..." else "Распознаю текст..."
        etOriginal.setText(""); etTranslated.setText("")

        activeJob = scope.launch {
            try {
                val ocr = withContext(Dispatchers.IO) {
                    try { OcrEngine.recognize(this@CropAndTranslateActivity, cropped, prefs.ocrLang) }
                    finally { if (cropped !== sourceBitmap) cropped.recycle() }
                }
                if (ocr.text.isBlank()) {
                    tvResultStatus.text = "Текст не найден — подправь рамку"
                    progressOcr.visibility = View.GONE; btnTranslate.isEnabled = true
                    return@launch
                }
                etOriginal.setText(ocr.text)
                tvResultStatus.text = "OCR: ${ocrLangLabel(ocr.usedLang)} • Перевожу..."
                val res = withContext(Dispatchers.IO) {
                    try { Translator.translate(ocr.text, prefs.targetLang, autoSwitchIfSame = true) }
                    catch (e: Exception) { null to (e.message ?: "нет сети") }
                }
                if (res is TranslationResult) {
                    etTranslated.setText(res.translatedText)
                    val srcLabel = if (res.detectedLang.isNotBlank()) Prefs.langLabel(res.detectedLang) else ocrLangLabel(ocr.usedLang)
                    val dstLabel = Prefs.langLabel(res.targetLang)
                    val autoTag = if (!res.targetLang.equals(prefs.targetLang, ignoreCase = true)) " (авто)" else ""
                    tvResultStatus.text = "$srcLabel → $dstLabel$autoTag"
                } else {
                    etTranslated.setText("Нет сети (${(res as Pair<*, *>).second}). Оригинал ниже.")
                    tvResultStatus.text = "OCR: ${ocrLangLabel(ocr.usedLang)} (офлайн)"
                }
            } catch (e: Exception) {
                tvResultStatus.text = "Ошибка: ${e.message}"
            } finally {
                progressOcr.visibility = View.GONE; btnTranslate.isEnabled = true
            }
        }
    }

    private fun translateExistingText(text: String, autoSwitchIfSame: Boolean) {
        progressOcr.visibility = View.VISIBLE
        tvResultStatus.text = "Перевожу..."
        scope.launch {
            try {
                val res = withContext(Dispatchers.IO) { Translator.translate(text, prefs.targetLang, autoSwitchIfSame) }
                etTranslated.setText(res.translatedText)
                val srcLabel = if (res.detectedLang.isNotBlank()) Prefs.langLabel(res.detectedLang) else "Авто"
                tvResultStatus.text = "$srcLabel → ${Prefs.langLabel(res.targetLang)}"
            } catch (e: Exception) {
                tvResultStatus.text = "Ошибка перевода: ${e.message}"
            } finally { progressOcr.visibility = View.GONE }
        }
    }

    private fun copyText(text: String, msg: String) {
        if (text.isBlank()) return
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("ScreenLens", text))
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
