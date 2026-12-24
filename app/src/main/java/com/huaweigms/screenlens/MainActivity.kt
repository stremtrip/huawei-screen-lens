package com.huaweigms.screenlens

import android.content.Intent
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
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

        tvTargetLang = findViewById(R.id.tvTargetLang)
        tvStatus = findViewById(R.id.tvStatus)
        btnGameMode = findViewById(R.id.btnGameMode)

        val rgOcrLang = findViewById<RadioGroup>(R.id.rgOcrLang)
        when (prefs.ocrLang) {
            "eng" -> findViewById<RadioButton>(R.id.rbEng).isChecked = true
            "rus" -> findViewById<RadioButton>(R.id.rbRus).isChecked = true
            "eng+rus" -> findViewById<RadioButton>(R.id.rbEngRus).isChecked = true
            else -> findViewById<RadioButton>(R.id.rbAuto).isChecked = true
        }
        rgOcrLang.setOnCheckedChangeListener { _, checkedId ->
            prefs.ocrLang = when (checkedId) {
                R.id.rbEng -> "eng"; R.id.rbRus -> "rus"; R.id.rbEngRus -> "eng+rus"; else -> "auto"
            }
        }

        tvTargetLang.text = "${Prefs.langLabel(prefs.targetLang)} (нажми для смены)"
        findViewById<LinearLayout>(R.id.btnTargetLang).setOnClickListener {
            val names = Prefs.targetLanguages.map { it.second }.toTypedArray()
            MaterialAlertDialogBuilder(this)
                .setTitle("Язык перевода")
                .setItems(names) { _, which ->
                    prefs.targetLang = Prefs.targetLanguages[which].first
                    tvTargetLang.text = "${Prefs.langLabel(prefs.targetLang)} (нажми для смены)"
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

        tvStatus.text = "Подготовка офлайн-словаря OCR..."
        scope.launch {
            try {
                withContext(Dispatchers.IO) { OcrEngine.ensureTessdata(this@MainActivity) }
                tvStatus.text = "Офлайн OCR готов (v1.4: Умная рамка + Перевод игр поверх экрана)"
            } catch (e: Exception) {
                tvStatus.text = "Ошибка подготовки OCR: ${e.message}"
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updateGameButton()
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
