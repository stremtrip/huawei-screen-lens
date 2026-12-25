package com.huaweigms.screenlens

import android.content.Intent
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.TextView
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
        tvStatus = findViewById(R.id.tvStatus)
        btnGameMode = findViewById(R.id.btnGameMode)

        refreshLangLabels()

        findViewById<LinearLayout>(R.id.btnOcrLang).setOnClickListener {
            val names = Prefs.ocrLanguages.map { it.second }.toTypedArray()
            MaterialAlertDialogBuilder(this)
                .setTitle("Язык текста на экране (OCR)")
                .setItems(names) { _, which ->
                    prefs.ocrLang = Prefs.ocrLanguages[which].first
                    refreshLangLabels()
                }.show()
        }

        findViewById<LinearLayout>(R.id.btnTargetLang).setOnClickListener {
            val names = Prefs.targetLanguages.map { it.second }.toTypedArray()
            MaterialAlertDialogBuilder(this)
                .setTitle("Язык перевода")
                .setItems(names) { _, which ->
                    prefs.targetLang = Prefs.targetLanguages[which].first
                    refreshLangLabels()
                }.show()
        }

        btnGameMode.setOnClickListener {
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

        tvStatus.text = "Распаковка офлайн-словарей (Европа, RU, JP, CN, KR)..."
        scope.launch {
            try {
                withContext(Dispatchers.IO) { OcrEngine.ensureTessdata(this@MainActivity) }
                tvStatus.text = "Офлайн OCR готов (v2.3 (ML Kit OCR): 8 словарей (чистый EN, Европа, RU, JP, CN, KR), двойное сканирование светлых и тёмных текстов)"
            } catch (e: Exception) {
                tvStatus.text = "Ошибка подготовки OCR: ${e.message}"
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshLangLabels()
        updateGameButton()
    }

    private fun refreshLangLabels() {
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
