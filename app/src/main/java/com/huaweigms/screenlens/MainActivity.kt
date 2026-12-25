package com.huaweigms.screenlens

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var prefs: Prefs
    private lateinit var tvOcrLang: TextView
    private lateinit var tvTargetLang: TextView
    private lateinit var tvOverlayStyle: TextView
    private lateinit var tvAiMode: TextView
    private lateinit var tvAiProvider: TextView
    private lateinit var etAiKey: EditText
    private lateinit var etAiModel: EditText
    private lateinit var etAiBaseUrl: EditText
    private lateinit var tvStatus: TextView
    private lateinit var btnGameMode: MaterialButton

    private val pickImageLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            val i = Intent(this, CropAndTranslateActivity::class.java).apply {
                putExtra(CropAndTranslateActivity.EXTRA_IMAGE_URI, uri.toString())
            }
            startActivity(i)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)

        tvOcrLang = findViewById(R.id.tvOcrLang)
        tvTargetLang = findViewById(R.id.tvTargetLang)
        tvOverlayStyle = findViewById(R.id.tvOverlayStyle)
        tvAiMode = findViewById(R.id.tvAiMode)
        tvAiProvider = findViewById(R.id.tvAiProvider)
        etAiKey = findViewById(R.id.etAiKey)
        etAiModel = findViewById(R.id.etAiModel)
        etAiBaseUrl = findViewById(R.id.etAiBaseUrl)
        tvStatus = findViewById(R.id.tvStatus)
        btnGameMode = findViewById(R.id.btnGameMode)

        etAiKey.setText(prefs.aiApiKey)
        etAiModel.setText(prefs.aiModel)
        etAiBaseUrl.setText(prefs.aiBaseUrl)
        refreshLabels()

        findViewById<LinearLayout>(R.id.btnAiMode).setOnClickListener {
            val names = Prefs.aiModes.map { it.second }.toTypedArray()
            MaterialAlertDialogBuilder(this)
                .setTitle("Выбор движка перевода")
                .setItems(names) { _, which ->
                    prefs.aiMode = Prefs.aiModes[which].first
                    refreshLabels()
                }.show()
        }

        findViewById<LinearLayout>(R.id.btnAiProvider).setOnClickListener {
            val names = Prefs.aiProviders.map { it.second }.toTypedArray()
            MaterialAlertDialogBuilder(this)
                .setTitle("Онлайн провайдер ИИ")
                .setItems(names) { _, which ->
                    val chosen = Prefs.aiProviders[which].first
                    prefs.aiProvider = chosen
                    val defModel = when (chosen) {
                        "groq" -> "openai/gpt-oss-20b"
                        "openai" -> "google/gemini-3.5-flash-lite"
                        else -> "gemini-3.5-flash-lite"
                    }
                    etAiModel.setText(defModel)
                    prefs.aiModel = defModel
                    refreshLabels()
                }.show()
        }

        findViewById<MaterialButton>(R.id.btnModelPreset).setOnClickListener {
            val presets = when (prefs.aiProvider) {
                "groq" -> Prefs.groqModelPresets
                "openai" -> Prefs.openRouterPresets
                else -> Prefs.geminiModelPresets
            }
            val labels = presets.map { it.second }.toTypedArray()
            MaterialAlertDialogBuilder(this)
                .setTitle("Быстрые и мощные модели")
                .setItems(labels) { _, which ->
                    etAiModel.setText(presets[which].first)
                }.show()
        }

        findViewById<MaterialButton>(R.id.btnSaveAi).setOnClickListener {
            saveAiInputs()
            Translator.clearCache()
            Toast.makeText(this, "Настройки ИИ сохранены", Toast.LENGTH_SHORT).show()
            refreshLabels()
        }

        findViewById<MaterialButton>(R.id.btnTestAi).setOnClickListener {
            saveAiInputs()
            tvStatus.text = "Проверка подключения к ИИ..."
            scope.launch {
                val msg = withContext(Dispatchers.IO) { AiOnlineClient.testConnection(prefs) }
                tvStatus.text = msg
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
            }
        }

        findViewById<LinearLayout>(R.id.btnOverlayStyle).setOnClickListener {
            val names = Prefs.overlayStyles.map { it.second }.toTypedArray()
            MaterialAlertDialogBuilder(this)
                .setTitle("Внешний вид наложения")
                .setItems(names) { _, which ->
                    prefs.overlayStyle = Prefs.overlayStyles[which].first
                    refreshLabels()
                }.show()
        }

        findViewById<LinearLayout>(R.id.btnOcrLang).setOnClickListener {
            val names = Prefs.ocrLanguages.map { it.second }.toTypedArray()
            MaterialAlertDialogBuilder(this)
                .setTitle("Язык текста на экране (OCR)")
                .setItems(names) { _, which ->
                    prefs.ocrLang = Prefs.ocrLanguages[which].first
                    refreshLabels()
                }.show()
        }

        findViewById<LinearLayout>(R.id.btnTargetLang).setOnClickListener {
            val names = Prefs.targetLanguages.map { it.second }.toTypedArray()
            MaterialAlertDialogBuilder(this)
                .setTitle("Язык перевода")
                .setItems(names) { _, which ->
                    prefs.targetLang = Prefs.targetLanguages[which].first
                    refreshLabels()
                }.show()
        }

        btnGameMode.setOnClickListener {
            saveAiInputs()
            if (GameTranslateService.isRunning) {
                stopService(Intent(this, GameTranslateService::class.java))
                updateGameButton()
            } else {
                val i = Intent(this, ScreenCaptureActivity::class.java).apply {
                    putExtra(ScreenCaptureActivity.EXTRA_MODE, ScreenCaptureActivity.MODE_GAME)
                }
                startActivity(i)
            }
        }

        findViewById<MaterialButton>(R.id.btnCaptureNow).setOnClickListener {
            startActivity(Intent(this, ScreenCaptureActivity::class.java))
        }
        findViewById<MaterialButton>(R.id.btnPickImage).setOnClickListener {
            pickImageLauncher.launch("image/*")
        }

        tvStatus.text = "Подготовка офлайн OCR..."
        scope.launch {
            try {
                withContext(Dispatchers.IO) { OcrEngine.ensureTessdata(this@MainActivity) }
                tvStatus.text = "Готово (v2.5: 60 FPS трекинг, пакетный перевод, Groq/Gemini)"
            } catch (e: Exception) {
                tvStatus.text = "Ошибка подготовки OCR: ${e.message}"
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshLabels()
        updateGameButton()
    }

    private fun saveAiInputs() {
        prefs.aiApiKey = etAiKey.text.toString().trim()
        val def = if (prefs.aiProvider == "groq") "openai/gpt-oss-20b" else "gemini-3.5-flash-lite"
        prefs.aiModel = etAiModel.text.toString().trim().ifEmpty { def }
        val baseUrl = etAiBaseUrl.text.toString().trim()
        if (baseUrl.isNotEmpty()) prefs.aiBaseUrl = baseUrl
    }

    private fun refreshLabels() {
        tvAiMode.text = "${Prefs.aiModeLabel(prefs.aiMode)} (нажми для смены)"
        val provLabel = Prefs.aiProviders.firstOrNull { it.first == prefs.aiProvider }?.second ?: prefs.aiProvider
        tvAiProvider.text = "$provLabel (нажми для смены)"
        etAiBaseUrl.visibility = if (prefs.aiProvider == "openai") View.VISIBLE else View.GONE
        tvOverlayStyle.text = "${Prefs.overlayStyleLabel(prefs.overlayStyle)} (нажми для смены)"
        tvOcrLang.text = "${Prefs.ocrLangLabel(prefs.ocrLang)} (нажми для смены)"
        tvTargetLang.text = "${Prefs.langLabel(prefs.targetLang)} (нажми для смены)"
    }

    private fun updateGameButton() {
        btnGameMode.text = if (GameTranslateService.isRunning) {
            "Остановить игровой автоперевод"
        } else {
            "Игровой автоперевод (поверх игр)"
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }
}
