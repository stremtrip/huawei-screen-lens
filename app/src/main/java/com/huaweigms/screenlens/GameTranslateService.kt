package com.huaweigms.screenlens

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.input.InputManager
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private data class TrackedBlock(
    val id: Long,
    val screenRect: Rect,
    val capRect: Rect,
    val originalText: String,
    val translatedText: String,
    val bgColor: Int,
    var anchor: FeatureAnchor?
)

private data class PendingBlock(
    val id: Long,
    val screenRect: Rect,
    val capRect: Rect,
    val originalText: String,
    val bgColor: Int
)

class GameTranslateService : Service() {

    companion object {
        private const val CHANNEL_ID = "screen_lens_game"
        private const val NOTIF_ID = 702
        private const val GRID_STEP = 4
        @Volatile var isRunning = false
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val trackerExecutor = Executors.newSingleThreadExecutor { r ->
        Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY); r.run() }, "GameMotionTracker")
    }
    private val ocrExecutor = Executors.newSingleThreadExecutor { r ->
        Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); r.run() }, "GameOcrWorker")
    }
    private val translateExecutor = Executors.newFixedThreadPool(8)
    private val trackerDispatcher = trackerExecutor.asCoroutineDispatcher()
    private val ocrDispatcher = ocrExecutor.asCoroutineDispatcher()
    private val translateDispatcher = translateExecutor.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + ocrDispatcher)

    private lateinit var wm: WindowManager
    private lateinit var prefs: Prefs

    private val readerLock = Any()
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var bgThread: HandlerThread? = null
    private var gameOcr: GameOcrSession? = null

    private var overlayView: GameOverlayView? = null
    private var controlBar: LinearLayout? = null

    @Volatile private var screenW = 1080
    @Volatile private var screenH = 2400
    @Volatile private var capW = 760
    @Volatile private var capH = 1690
    @Volatile private var cachedBarRectScreen: Rect? = null

    private var rawBuf = ByteArray(0)
    private var rawNeeded = 0
    private var rawRowStride = 0
    private var rawPixelStride = 4
    private var prevGrid: LumaGrid? = null
    private var prevMasksGrid: List<Rect> = emptyList()

    private val idGen = AtomicLong(1L)
    private val sessionEpoch = AtomicLong(1L)
    private val sceneEpoch = AtomicLong(1L)
    private val blocksLock = Any()
    private val trackedBlocks = mutableListOf<TrackedBlock>()
    private val pendingBlocks = mutableListOf<PendingBlock>()

    @Volatile private var autoMode = true
    @Volatile private var pendingOcr = true
    @Volatile private var forceCleanNext = false
    @Volatile private var lastMotionMs = 0L
    @Volatile private var lastOcrMs = 0L
    private val ocrBusy = AtomicBoolean(false)

    private val gameLangCycle = listOf("auto", "eng", "latin", "jpn", "chi_sim", "kor", "rus")
    private val modeCycle = listOf("fast", "ai_text", "ai_vision")

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        prefs = Prefs(this)

        try {
            startGameForeground()
        } catch (e: Exception) {
            Toast.makeText(this, "Ошибка сервиса: ${e.message}", Toast.LENGTH_LONG).show()
            stopSelf()
            return START_NOT_STICKY
        }

        val code = CaptureSession.resultCode
        val data = CaptureSession.data
        CaptureSession.data = null
        if (code != Activity.RESULT_OK || data == null) {
            Toast.makeText(this, "Нет разрешения на захват экрана", Toast.LENGTH_SHORT).show()
            stopSelf()
            return START_NOT_STICKY
        }

        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = mgr.getMediaProjection(code, data) ?: run { stopSelf(); return START_NOT_STICKY }
        projection = mp
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { mainHandler.post { shutdown() } }
        }, mainHandler)

        val (sw, sh) = getCurrentScreenSize()
        applyCaptureDimensions(sw, sh)

        bgThread = HandlerThread("GameOcrReader").apply { start() }
        imageReader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 3)
        virtualDisplay = mp.createVirtualDisplay(
            "ScreenLensGame", capW, capH,
            (resources.displayMetrics.densityDpi * capW / screenW.coerceAtLeast(1)).coerceAtLeast(160),
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader!!.surface, null, Handler(bgThread!!.looper)
        )

        setupOverlays()
        isRunning = true
        Toast.makeText(this, "v2.4 (${Prefs.aiModeShortTag(prefs.aiMode)}) запущен", Toast.LENGTH_SHORT).show()

        scope.launch(ocrDispatcher) {
            gameOcr = GameOcrSession(this@GameTranslateService, prefs.ocrLang, prefs.targetLang)
            pendingOcr = true
        }

        scope.launch(trackerDispatcher) {
            delay(150)
            while (isActive && isRunning) {
                try { trackerTick() } catch (_: Exception) {}
                delay(33)
            }
        }
        return START_NOT_STICKY
    }

    private fun applyCaptureDimensions(sw: Int, sh: Int) {
        screenW = sw; screenH = sh
        val shortSide = minOf(sw, sh).coerceAtLeast(1)
        val scale = minOf(1.0f, 760f / shortSide.toFloat())
        capW = (sw * scale).toInt().coerceAtLeast(380)
        capH = (sh * scale).toInt().coerceAtLeast(380)
    }

    private fun startGameForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Перевод игр", NotificationManager.IMPORTANCE_LOW))
        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Huawei Screen Lens — Перевод игр")
            .setContentText("30 FPS трекинг и гибридный ИИ-перевод активен")
            .setSmallIcon(R.drawable.ic_game_tile)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun safeTouchPassAlpha(): Float {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val im = getSystemService(Context.INPUT_SERVICE) as InputManager
            (im.maximumObscuringOpacityForTouch - 0.02f).coerceIn(0.55f, 0.78f)
        } else 0.94f
    }

    private fun setupOverlays() {
        val ov = GameOverlayView(this).apply { visibility = View.GONE }
        val ovParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            alpha = safeTouchPassAlpha()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        wm.addView(ov, ovParams)
        overlayView = ov

        val dp = resources.displayMetrics.density
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding((4 * dp).toInt(), (3 * dp).toInt(), (4 * dp).toInt(), (3 * dp).toInt())
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E0141829")); cornerRadius = 22f * dp
                setStroke((1.5f * dp).toInt(), Color.parseColor("#00D2FF"))
            }
        }
        val barParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START; x = (10 * dp).toInt(); y = (100 * dp).toInt() }

        val dragHandle = makePillBtn("⋮", Color.parseColor("#8E96B0"), 14f)
        val bAuto = makePillBtn("⏸", Color.parseColor("#00D2FF"), 14f)
        val bScan = makePillBtn("↻", Color.WHITE, 14f)
        val bMode = makePillBtn(Prefs.aiModeShortTag(prefs.aiMode), Color.parseColor("#C792EA"), 11f)
        val bLang = makePillBtn(Prefs.ocrShortTag(prefs.ocrLang), Color.parseColor("#7CFF9B"), 11f)
        val bZone = makePillBtn(zoneSymbol(prefs.gameScanZone), Color.parseColor("#FFB300"), 14f)
        val bEye = makePillBtn("👁", Color.WHITE, 13f)
        val bClose = makePillBtn("✕", Color.parseColor("#FF5C77"), 13f)

        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0
        dragHandle.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> { downX = ev.rawX; downY = ev.rawY; startX = barParams.x; startY = barParams.y; true }
                MotionEvent.ACTION_MOVE -> {
                    barParams.x = startX + (ev.rawX - downX).toInt()
                    barParams.y = startY + (ev.rawY - downY).toInt()
                    try { wm.updateViewLayout(bar, barParams) } catch (_: Exception) {}
                    updateCachedBarRect(); true
                }
                else -> false
            }
        }
        bAuto.setOnClickListener {
            autoMode = !autoMode; bAuto.text = if (autoMode) "⏸" else "▶"
            Toast.makeText(this, if (autoMode) "Автоперевод: ВКЛ" else "Пауза (жми ↻)", Toast.LENGTH_SHORT).show()
        }
        bScan.setOnClickListener { forceCleanNext = true; pendingOcr = true }
        bScan.setOnLongClickListener {
            clearAllBlocks(); Translator.clearCache(); forceCleanNext = true; pendingOcr = true
            Toast.makeText(this, "Кэш и плашки сброшены", Toast.LENGTH_SHORT).show(); true
        }
        bMode.setOnClickListener {
            val next = modeCycle[(modeCycle.indexOf(prefs.aiMode).coerceAtLeast(0) + 1) % modeCycle.size]
            if (next != "fast" && !prefs.hasAiKey()) {
                Toast.makeText(this, "Добавь API-ключ в приложении", Toast.LENGTH_LONG).show(); return@setOnClickListener
            }
            prefs.aiMode = next; bMode.text = Prefs.aiModeShortTag(next); clearAllBlocks()
            Toast.makeText(this, Prefs.aiModeLabel(next), Toast.LENGTH_SHORT).show()
            forceCleanNext = true; pendingOcr = true
        }
        bLang.setOnClickListener {
            val next = gameLangCycle[(gameLangCycle.indexOf(prefs.ocrLang).coerceAtLeast(0) + 1) % gameLangCycle.size]
            prefs.ocrLang = next; bLang.text = Prefs.ocrShortTag(next); clearAllBlocks()
            Toast.makeText(this, "OCR: ${Prefs.ocrLangLabel(next)}", Toast.LENGTH_SHORT).show()
            scope.launch(ocrDispatcher) { gameOcr?.switchLanguage(next, prefs.targetLang); forceCleanNext = true; pendingOcr = true }
        }
        bZone.setOnClickListener {
            prefs.gameScanZone = (prefs.gameScanZone + 1) % 3; bZone.text = zoneSymbol(prefs.gameScanZone); clearAllBlocks()
            val (w, h) = getCurrentScreenSize()
            ov.showZoneHint(getScanRect(w, h, prefs.gameScanZone))
            mainHandler.postDelayed({ ov.showZoneHint(null) }, 1000)
            forceCleanNext = true; pendingOcr = true
        }
        bEye.setOnClickListener { ov.translationsVisible = !ov.translationsVisible; bEye.alpha = if (ov.translationsVisible) 1f else 0.4f }
        bClose.setOnClickListener { shutdown() }

        listOf(dragHandle, bAuto, bScan, bMode, bLang, bZone, bEye, bClose).forEach { bar.addView(it) }
        wm.addView(bar, barParams); controlBar = bar; bar.post { updateCachedBarRect() }
    }

    private fun updateCachedBarRect() {
        val bar = controlBar ?: return; val loc = IntArray(2); bar.getLocationOnScreen(loc)
        cachedBarRectScreen = Rect(loc[0] - 10, loc[1] - 10, loc[0] + bar.width + 10, loc[1] + bar.height + 10)
    }
    private fun makePillBtn(label: String, color: Int, sizeSp: Float): TextView {
        val dp = resources.displayMetrics.density
        return TextView(this).apply { text = label; setTextColor(color); textSize = sizeSp; gravity = Gravity.CENTER; setPadding((6 * dp).toInt(), (4 * dp).toInt(), (6 * dp).toInt(), (4 * dp).toInt()) }
    }
    private fun zoneSymbol(z: Int): String = when (z) { 1 -> "▄"; 2 -> "▣"; else -> "⬚" }
    private fun getScanRect(w: Int, h: Int, zone: Int): Rect = when (zone) {
        1 -> Rect((w * 0.03f).toInt(), (h * 0.56f).toInt(), (w * 0.97f).toInt(), (h * 0.97f).toInt())
        2 -> Rect((w * 0.05f).toInt(), (h * 0.18f).toInt(), (w * 0.95f).toInt(), (h * 0.82f).toInt())
        else -> Rect(0, (h * 0.04f).toInt(), w, (h * 0.96f).toInt())
    }
    private fun clearAllBlocks() {
        sessionEpoch.incrementAndGet(); sceneEpoch.incrementAndGet()
        synchronized(blocksLock) { trackedBlocks.clear(); pendingBlocks.clear() }
        prevGrid = null; mainHandler.post { overlayView?.updateBlocks(emptyList()) }
    }
    private fun pushOverlaySnapshot() {
        val snap = synchronized(blocksLock) { trackedBlocks.map { TextBlock(Rect(it.screenRect), it.originalText, it.bgColor, it.translatedText) } }
        mainHandler.post { overlayView?.updateBlocks(snap) }
    }
=== КУСОК 1/4 ОК ===cat
=== КУСОК 2/4 ОК ===cat
=== КУСОК 3/4 ОК ===cat
