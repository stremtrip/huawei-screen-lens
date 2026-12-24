package com.huaweigms.screenlens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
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
    private lateinit var prefs: Prefs
    private lateinit var ivPreview: ImageView
    private lateinit var cropOverlay: CropOverlayView
    private lateinit var cardResult: View
    private lateinit var progressOcr: View
    private lateinit var tvResultStatus: TextView
    private lateinit var btnChangeLang: TextView
    private lateinit var etOriginal: EditText
    private lateinit var etTranslated: EditText
    private lateinit var btnTranslate: MaterialButton

    private var sourceBitmap: Bitmap? = null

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
        etOriginal = findViewById(R.id.etOriginal)
        etTranslated = findViewById(R.id.etTranslated)
        btnTranslate = findViewById(R.id.btnTranslate)

        updateLangChip()

        sourceBitmap = loadIncomingBitmap()
        if (sourceBitmap == null) {
            Toast.makeText(this, "Не удалось загрузить изображение", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        ivPreview.setImageBitmap(sourceBitmap)

        findViewById<MaterialButton>(R.id.btnSelectAll).setOnClickListener { cropOverlay.selectAll() }
        findViewById<MaterialButton>(R.id.btnClose).setOnClickListener { finish() }
        findViewById<TextView>(R.id.btnHideResult).setOnClickListener { cardResult.visibility = View.GONE }

        btnTranslate.setOnClickListener { runOcrAndTranslate() }

        btnChangeLang.setOnClickListener {
            val names = Prefs.targetLanguages.map { it.second }.toTypedArray()
            MaterialAlertDialogBuilder(this)
                .setTitle("Перевести на язык")
                .setItems(names) { _, which ->
                    prefs.targetLang = Prefs.targetLanguages[which].first
                    updateLangChip()
                    val text = etOriginal.text.toString().trim()
                    if (text.isNotEmpty()) translateExistingText(text)
                }.show()
        }

        findViewById<MaterialButton>(R.id.btnRetranslate).setOnClickListener {
            val text = etOriginal.text.toString().trim()
            if (text.isNotEmpty()) translateExistingText(text)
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

    private fun updateLangChip() {
        btnChangeLang.text = "→ ${Prefs.langLabel(prefs.targetLang)}"
    }

    private fun loadIncomingBitmap(): Bitmap? {
        val path = intent.getStringExtra(EXTRA_IMAGE_PATH)
        if (!path.isNullOrBlank()) {
            return BitmapFactory.decodeFile(path)
        }
        val uri: Uri? = when {
            intent.action == Intent.ACTION_SEND -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
            }
            intent.hasExtra(EXTRA_IMAGE_URI) -> Uri.parse(intent.getStringExtra(EXTRA_IMAGE_URI))
            else -> null
        }
        if (uri != null) {
            return try {
                contentResolver.openInputStream(uri)?.use { stream ->
                    val raw = BitmapFactory.decodeStream(stream) ?: return null
                    if (raw.width > 2200 || raw.height > 2200) {
                        val ratio = 2200f / maxOf(raw.width, raw.height)
                        val scaled = Bitmap.createScaledBitmap(raw, (raw.width * ratio).toInt(), (raw.height * ratio).toInt(), true)
                        raw.recycle()
                        scaled
                    } else raw
                }
            } catch (_: Exception) { null }
        }
        return null
    }

    private fun cropSelectedBitmap(): Bitmap? {
        val bmp = sourceBitmap ?: return null
        val inv = Matrix()
        if (!ivPreview.imageMatrix.invert(inv)) return bmp
        val mapped = RectF(cropOverlay.selection)
        inv.mapRect(mapped)

        val left = mapped.left.toInt().coerceIn(0, bmp.width - 1)
        val top = mapped.top.toInt().coerceIn(0, bmp.height - 1)
        val right = mapped.right.toInt().coerceIn(left + 1, bmp.width)
        val bottom = mapped.bottom.toInt().coerceIn(top + 1, bmp.height)
        return Bitmap.createBitmap(bmp, left, top, right - left, bottom - top)
    }

    private fun runOcrAndTranslate() {
        val cropped = cropSelectedBitmap() ?: return
        cardResult.visibility = View.VISIBLE
        progressOcr.visibility = View.VISIBLE
        btnTranslate.isEnabled = false
        tvResultStatus.text = "Распознаю текст офлайн (${prefs.ocrLang})..."
        etOriginal.setText("")
        etTranslated.setText("")

        scope.launch {
            try {
                val text = withContext(Dispatchers.IO) {
                    try {
                        OcrEngine.recognize(this@CropAndTranslateActivity, cropped, prefs.ocrLang)
                    } finally {
                        if (cropped !== sourceBitmap) cropped.recycle()
                    }
                }
                if (text.isBlank()) {
                    tvResultStatus.text = "Текст не найден — попробуй выделить область точнее"
                    progressOcr.visibility = View.GONE
                    btnTranslate.isEnabled = true
                    return@launch
                }
                etOriginal.setText(text)
                tvResultStatus.text = "Перевожу..."
                val translated = withContext(Dispatchers.IO) {
                    try {
                        Translator.translate(text, prefs.targetLang)
                    } catch (e: Exception) {
                        "Нет сети для перевода (${e.message}). Распознанный текст доступен ниже."
                    }
                }
                etTranslated.setText(translated)
                tvResultStatus.text = "Готово (OCR: ${prefs.ocrLang})"
            } catch (e: Exception) {
                tvResultStatus.text = "Ошибка: ${e.message}"
            } finally {
                progressOcr.visibility = View.GONE
                btnTranslate.isEnabled = true
            }
        }
    }

    private fun translateExistingText(text: String) {
        progressOcr.visibility = View.VISIBLE
        tvResultStatus.text = "Перевожу..."
        scope.launch {
            try {
                val translated = withContext(Dispatchers.IO) { Translator.translate(text, prefs.targetLang) }
                etTranslated.setText(translated)
                tvResultStatus.text = "Готово"
            } catch (e: Exception) {
                tvResultStatus.text = "Ошибка перевода: ${e.message}"
            } finally {
                progressOcr.visibility = View.GONE
            }
        }
    }

    private fun copyText(text: String, msg: String) {
        if (text.isBlank()) return
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("ScreenLens", text))
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
