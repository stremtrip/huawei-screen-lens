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
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

private data class PatchSig(val grid: IntArray, val contrast: Int)
private data class FpDiff(val avgDiff: Int, val changedCells: Int)

private data class TrackedBlock(
    val id: Long,
    val screenRect: Rect,
    val capRect: Rect,
    val originalText: String,
    val translatedText: String,
    val bgColor: Int,
    var patchSig: PatchSig
)

private data class PendingBlock(
    val id: Long,
    val screenRect: Rect,
    val capRect: Rect,
    val originalText: String,
    val bgColor: Int,
    val patchSig: PatchSig
)

class GameTranslateService : Service() {

    companion object {
        private const val CHANNEL_ID = "screen_lens_game"
        private const val NOTIF_ID = 702
        @Volatile var isRunning = false
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ocrExecutor = Executors.newSingleThreadExecutor { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "GameOcrWorker")
    }
    private val ocrDispatcher = ocrExecutor.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + ocrDispatcher)

    private lateinit var wm: WindowManager
    private lateinit var prefs: Prefs

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var bgThread: HandlerThread? = null
    private var gameOcr: GameOcrSession? = null

    private var overlayView: GameOverlayView? = null
    private var controlBar: LinearLayout? = null

    private var screenW = 1080
    private var screenH = 2400
    private var capW = 900
    private var capH = 2000

    private val idGen = AtomicLong(1L)
    private val sessionEpoch = AtomicLong(1L)
    private val blocksLock = Any()
    private val trackedBlocks = mutableListOf<TrackedBlock>()
    private val pendingBlocks = mutableListOf<PendingBlock>()

    @Volatile private var autoMode = true
    private val scanning = AtomicBoolean(false)
    private var lastUncoveredFp: IntArray? = null
    private var lastCapturedCopy: Bitmap? = null

    private val gameLangCycle = listOf("auto", "eng", "latin", "jpn", "chi_sim", "kor", "rus")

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
            "ScreenLensGame", capW, capH, (resources.displayMetrics.densityDpi * capW / screenW.coerceAtLeast(1)).coerceAtLeast(160),
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader!!.surface, null, Handler(bgThread!!.looper)
        )

        setupOverlays()
        isRunning = true
        Toast.makeText(this, "Перевод игр: ${Prefs.ocrLangLabel(prefs.ocrLang)}", Toast.LENGTH_SHORT).show()

        scope.launch {
            gameOcr = GameOcrSession(this@GameTranslateService, prefs.ocrLang, prefs.targetLang)
            delay(450)
            while (isActive && isRunning) {
                if (autoMode && overlayView?.translationsVisible == true) {
                    performScan(forceClean = false)
                }
                delay(1200)
            }
        }
        return START_NOT_STICKY
    }

    private fun applyCaptureDimensions(sw: Int, sh: Int) {
        screenW = sw; screenH = sh
        val shortSide = minOf(sw, sh).coerceAtLeast(1)
        val scale = minOf(1.0f, 900f / shortSide.toFloat())
        capW = (sw * scale).toInt().coerceAtLeast(420)
        capH = (sh * scale).toInt().coerceAtLeast(420)
    }

    private fun startGameForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Перевод игр", NotificationManager.IMPORTANCE_LOW))
        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Huawei Screen Lens — Перевод игр")
            .setContentText("Чистый автоперевод поверх игр активен")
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
        } else {
            0.94f
        }
    }

    private fun setupOverlays() {
        val ov = GameOverlayView(this).apply { visibility = View.GONE }
        val ovParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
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
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((5 * dp).toInt(), (4 * dp).toInt(), (5 * dp).toInt(), (4 * dp).toInt())
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E0141829"))
                cornerRadius = 22f * dp
                setStroke((1.5f * dp).toInt(), Color.parseColor("#00D2FF"))
            }
        }

        val barParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (12 * dp).toInt()
            y = (100 * dp).toInt()
        }

        val dragHandle = makePillBtn("⋮", Color.parseColor("#8E96B0"), 15f)
        val bAuto = makePillBtn("⏸", Color.parseColor("#00D2FF"), 15f)
        val bScan = makePillBtn("↻", Color.WHITE, 15f)
        val bLang = makePillBtn(Prefs.ocrShortTag(prefs.ocrLang), Color.parseColor("#7CFF9B"), 12f)
        val bZone = makePillBtn(zoneSymbol(prefs.gameScanZone), Color.parseColor("#FFB300"), 15f)
        val bEye = makePillBtn("👁", Color.WHITE, 14f)
        val bClose = makePillBtn("✕", Color.parseColor("#FF5C77"), 14f)

        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0
        dragHandle.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> { downX = ev.rawX; downY = ev.rawY; startX = barParams.x; startY = barParams.y; true }
                MotionEvent.ACTION_MOVE -> {
                    barParams.x = startX + (ev.rawX - downX).toInt()
                    barParams.y = startY + (ev.rawY - downY).toInt()
                    try { wm.updateViewLayout(bar, barParams) } catch (_: Exception) {}
                    true
                }
                else -> false
            }
        }

        bAuto.setOnClickListener {
            autoMode = !autoMode
            bAuto.text = if (autoMode) "⏸" else "▶"
            Toast.makeText(this, if (autoMode) "Автоперевод: ВКЛ" else "Автоперевод: пауза (жми ↻)", Toast.LENGTH_SHORT).show()
        }

        bScan.setOnClickListener {
            lastUncoveredFp = null
            scope.launch { performScan(forceClean = true) }
        }

        bScan.setOnLongClickListener {
            clearAllBlocks()
            lastUncoveredFp = null
            Toast.makeText(this, "Плашки очищены, сканирую заново", Toast.LENGTH_SHORT).show()
            scope.launch { performScan(forceClean = true) }
            true
        }

        bLang.setOnClickListener {
            val idx = gameLangCycle.indexOf(prefs.ocrLang).let { if (it < 0) 0 else it }
            val next = gameLangCycle[(idx + 1) % gameLangCycle.size]
            prefs.ocrLang = next
            bLang.text = Prefs.ocrShortTag(next)
            clearAllBlocks()
            lastUncoveredFp = null
            Toast.makeText(this, "OCR: ${Prefs.ocrLangLabel(next)}", Toast.LENGTH_SHORT).show()
            scope.launch {
                gameOcr?.switchLanguage(next, prefs.targetLang)
                performScan(forceClean = true)
            }
        }

        bZone.setOnClickListener {
            prefs.gameScanZone = (prefs.gameScanZone + 1) % 3
            bZone.text = zoneSymbol(prefs.gameScanZone)
            clearAllBlocks()
            lastUncoveredFp = null
            val label = when (prefs.gameScanZone) {
                1 -> "Зона: низ (диалоги)"
                2 -> "Зона: центр"
                else -> "Зона: весь экран"
            }
            Toast.makeText(this, label, Toast.LENGTH_SHORT).show()
            val (w, h) = getCurrentScreenSize()
            ov.showZoneHint(getScanRect(w, h, prefs.gameScanZone))
            mainHandler.postDelayed({ ov.showZoneHint(null) }, 1200)
            scope.launch { performScan(forceClean = true) }
        }

        bEye.setOnClickListener {
            ov.translationsVisible = !ov.translationsVisible
            bEye.alpha = if (ov.translationsVisible) 1.0f else 0.4f
        }

        bClose.setOnClickListener { shutdown() }

        listOf(dragHandle, bAuto, bScan, bLang, bZone, bEye, bClose).forEach { bar.addView(it) }
        wm.addView(bar, barParams)
        controlBar = bar
    }

    private fun makePillBtn(label: String, color: Int, sizeSp: Float): TextView {
        val dp = resources.displayMetrics.density
        return TextView(this).apply {
            text = label
            setTextColor(color)
            textSize = sizeSp
            gravity = Gravity.CENTER
            setPadding((7 * dp).toInt(), (5 * dp).toInt(), (7 * dp).toInt(), (5 * dp).toInt())
        }
    }

    private fun zoneSymbol(z: Int): String = when (z) { 1 -> "▄"; 2 -> "▣"; else -> "⬚" }

    private fun getScanRect(w: Int, h: Int, zone: Int): Rect = when (zone) {
        1 -> Rect((w * 0.03f).toInt(), (h * 0.56f).toInt(), (w * 0.97f).toInt(), (h * 0.97f).toInt())
        2 -> Rect((w * 0.05f).toInt(), (h * 0.18f).toInt(), (w * 0.95f).toInt(), (h * 0.82f).toInt())
        else -> Rect(0, (h * 0.04f).toInt(), w, (h * 0.96f).toInt())
    }

    private fun clearAllBlocks() {
        sessionEpoch.incrementAndGet()
        synchronized(blocksLock) {
            trackedBlocks.clear()
            pendingBlocks.clear()
        }
        mainHandler.post { overlayView?.updateBlocks(emptyList()) }
    }

    private fun pushOverlaySnapshot() {
        val snapshot = synchronized(blocksLock) {
            trackedBlocks.map { TextBlock(Rect(it.screenRect), it.originalText, it.bgColor, it.translatedText) }
        }
        mainHandler.post { overlayView?.updateBlocks(snapshot) }
    }

    private fun drainReader() {
        try { imageReader?.acquireLatestImage()?.close() } catch (_: Exception) {}
    }

    private suspend fun captureCleanFrameWithoutOverlay(): Bitmap? {
        drainReader()
        withContext(Dispatchers.Main) { overlayView?.visibility = View.GONE }
        // Ждём 85мс, чтобы SurfaceFlinger скомпозитил чистый кадр БЕЗ нашего оверлея
        delay(85)
        var clean: Bitmap? = null
        for (attempt in 0 until 8) {
            clean = acquireFrameBitmap(useFallback = false)
            if (clean != null) break
            delay(25)
        }
        withContext(Dispatchers.Main) {
            if (overlayView?.hasVisibleContent() == true) overlayView?.visibility = View.VISIBLE
        }
        return clean
    }

    private suspend fun performScan(forceClean: Boolean) {
        val ocr = gameOcr ?: return
        if (!scanning.compareAndSet(false, true)) return
        try {
            val (sw, sh) = withContext(Dispatchers.Main) { getCurrentScreenSize() }
            if (sw != screenW || sh != screenH) {
                clearAllBlocks()
                withContext(Dispatchers.Main) { resizeCapture(sw, sh) }
                delay(160)
            }

            val barRectScreen = withContext(Dispatchers.Main) { getControlBarRect() }
            val scaleX = screenW.toFloat() / capW.toFloat()
            val scaleY = screenH.toFloat() / capH.toFloat()
            val hasExisting = synchronized(blocksLock) { trackedBlocks.isNotEmpty() }

            if (forceClean && hasExisting) {
                val cleanFull = captureCleanFrameWithoutOverlay() ?: return
                val zoneCap = getScanRect(cleanFull.width, cleanFull.height, prefs.gameScanZone)
                val cleanCrop = cropSafe(cleanFull, zoneCap)
                cleanFull.recycle()

                val rawDetected = try { ocr.recognizeBlocks(cleanCrop, emptyList()) } catch (_: Exception) { emptyList() }
                val detected = filterOutBar(rawDetected, zoneCap, scaleX, scaleY, barRectScreen)
                reconcileBlocks(cleanCrop, detected, zoneCap, scaleX, scaleY)
                cleanCrop.recycle()
                lastUncoveredFp = null
                return
            }

            val preview = acquireFrameBitmap(useFallback = forceClean || !hasExisting) ?: return
            val zoneCap = getScanRect(preview.width, preview.height, prefs.gameScanZone)
            val previewCrop = cropSafe(preview, zoneCap)
            preview.recycle()

            val activeMaskRects = synchronized(blocksLock) {
                val list = mutableListOf<Rect>()
                for (b in trackedBlocks) list.add(inflatedMaskRect(b.capRect, zoneCap))
                for (p in pendingBlocks) list.add(inflatedMaskRect(p.capRect, zoneCap))
                list
            }

            val barCapRect = barRectScreen?.let {
                Rect(
                    ((it.left / scaleX) - zoneCap.left).toInt(),
                    ((it.top / scaleY) - zoneCap.top).toInt(),
                    ((it.right / scaleX) - zoneCap.left).toInt(),
                    ((it.bottom / scaleY) - zoneCap.top).toInt()
                )
            }
            val excludeForFp = if (barCapRect != null) activeMaskRects + barCapRect else activeMaskRects

            val currUncoveredFp = computeMaskedFingerprint(previewCrop, excludeForFp)
            val prevFp = lastUncoveredFp
            val diff = if (prevFp != null) maskedFpDiff(prevFp, currUncoveredFp) else FpDiff(999, 999)
            lastUncoveredFp = currUncoveredFp

            // Экран существенно поменялся и есть старые блоки -> делаем чистую сверку БЕЗ нашего оверлея
            if ((diff.avgDiff >= 11 || diff.changedCells >= 22) && hasExisting) {
                previewCrop.recycle()
                val cleanFull = captureCleanFrameWithoutOverlay() ?: return
                val cleanCrop = cropSafe(cleanFull, zoneCap)
                cleanFull.recycle()

                val rawDetected = try { ocr.recognizeBlocks(cleanCrop, emptyList()) } catch (_: Exception) { emptyList() }
                val detected = filterOutBar(rawDetected, zoneCap, scaleX, scaleY, barRectScreen)
                reconcileBlocks(cleanCrop, detected, zoneCap, scaleX, scaleY)
                cleanCrop.recycle()
                return
            }

            // Тихое досканирование свободных участков (старые плашки замаскированы с запасом, поэтому не мигают и не перечитываются)
            if (!forceClean && prevFp != null && diff.avgDiff < 3 && diff.changedCells < 2) {
                previewCrop.recycle()
                return
            }

            val maskWithBar = if (barCapRect != null) activeMaskRects + barCapRect else activeMaskRects
            val rawNew = try {
                ocr.recognizeBlocks(previewCrop, maskWithBar)
            } catch (_: Exception) {
                emptyList()
            }
            val newDetected = filterOutBar(rawNew, zoneCap, scaleX, scaleY, barRectScreen)
            for (cand in newDetected) {
                val sr = toScreenRect(cand.rect, zoneCap, scaleX, scaleY)
                val overlapsActive = synchronized(blocksLock) {
                    trackedBlocks.any { rectsNearOrOverlap(it.screenRect, sr, 10) } ||
                        pendingBlocks.any { rectsNearOrOverlap(it.screenRect, sr, 10) }
                }
                if (!overlapsActive) {
                    val sig = computePatchSig(previewCrop, cand.rect)
                    enqueueBlockTranslation(sr, cand.rect, cand.originalText, cand.bgColor, sig)
                }
            }
            previewCrop.recycle()
        } catch (_: Exception) {
            withContext(Dispatchers.Main) {
                if (overlayView?.hasVisibleContent() == true) overlayView?.visibility = View.VISIBLE
            }
        } finally {
            scanning.set(false)
        }
    }

    private fun inflatedMaskRect(capRect: Rect, zoneCap: Rect): Rect {
        val padX = 18
        val padY = (capRect.height() * 0.45f).toInt().coerceIn(14, 42)
        return Rect(
            (capRect.left - padX).coerceAtLeast(0),
            (capRect.top - padY).coerceAtLeast(0),
            (capRect.right + padX).coerceAtMost(zoneCap.width()),
            (capRect.bottom + padY).coerceAtMost(zoneCap.height())
        )
    }

    private fun rectsNearOrOverlap(a: Rect, b: Rect, margin: Int): Boolean {
        val expanded = Rect(a.left - margin, a.top - margin, a.right + margin, a.bottom + margin)
        return OcrEngine.overlapRatio(expanded, b) > 0.15f
    }

    private fun reconcileBlocks(
        cleanCrop: Bitmap,
        detected: List<TextBlock>,
        zoneCap: Rect,
        scaleX: Float,
        scaleY: Float
    ) {
        val detectedScreen = detected.map { it to toScreenRect(it.rect, zoneCap, scaleX, scaleY) }
        val consumed = BooleanArray(detectedScreen.size)
        var changed = false

        synchronized(blocksLock) {
            val iter = trackedBlocks.iterator()
            while (iter.hasNext()) {
                val existing = iter.next()
                var bestIdx = -1
                var bestOverlap = 0.20f
                for (i in detectedScreen.indices) {
                    if (consumed[i]) continue
                    val ov = OcrEngine.overlapRatio(existing.screenRect, detectedScreen[i].second)
                    if (ov > bestOverlap) {
                        bestOverlap = ov
                        bestIdx = i
                    }
                }

                if (bestIdx >= 0) {
                    val (det, _) = detectedScreen[bestIdx]
                    if (textSimilarity(existing.originalText, det.originalText) >= 0.65f) {
                        existing.patchSig = computePatchSig(cleanCrop, existing.capRect)
                        consumed[bestIdx] = true
                    } else {
                        iter.remove()
                        changed = true
                    }
                } else {
                    val currSig = computePatchSig(cleanCrop, existing.capRect)
                    if (isPatchChanged(existing.patchSig, currSig)) {
                        iter.remove()
                        changed = true
                    }
                }
            }
        }

        if (changed) pushOverlaySnapshot()

        for (i in detectedScreen.indices) {
            if (consumed[i]) continue
            val (det, sr) = detectedScreen[i]
            val alreadyPending = synchronized(blocksLock) {
                pendingBlocks.any { OcrEngine.overlapRatio(it.screenRect, sr) > 0.25f }
            }
            if (!alreadyPending) {
                val sig = computePatchSig(cleanCrop, det.rect)
                enqueueBlockTranslation(sr, det.rect, det.originalText, det.bgColor, sig)
            }
        }
    }

    private fun enqueueBlockTranslation(
        screenRect: Rect,
        capRect: Rect,
        originalText: String,
        bgColor: Int,
        patchSig: PatchSig
    ) {
        val target = prefs.targetLang
        val (hit, cachedVal) = Translator.getCachedGameTranslation(originalText, target)
        if (hit) {
            if (cachedVal != null) {
                synchronized(blocksLock) {
                    trackedBlocks.removeAll { OcrEngine.overlapRatio(it.screenRect, screenRect) > 0.28f }
                    trackedBlocks.add(
                        TrackedBlock(idGen.getAndIncrement(), screenRect, Rect(capRect), originalText, cachedVal, bgColor, patchSig)
                    )
                }
                pushOverlaySnapshot()
            }
            return
        }

        val epoch = sessionEpoch.get()
        val id = idGen.getAndIncrement()
        val pending = PendingBlock(id, screenRect, Rect(capRect), originalText, bgColor, patchSig)
        synchronized(blocksLock) { pendingBlocks.add(pending) }

        scope.launch(Dispatchers.IO) {
            val translated = try {
                Translator.translateGameBlock(originalText, target)
            } catch (_: Exception) {
                null
            }
            if (!isRunning || sessionEpoch.get() != epoch) return@launch

            var shouldUpdate = false
            synchronized(blocksLock) {
                pendingBlocks.removeAll { it.id == id }
                if (!translated.isNullOrBlank()) {
                    trackedBlocks.removeAll { OcrEngine.overlapRatio(it.screenRect, screenRect) > 0.28f }
                    trackedBlocks.add(
                        TrackedBlock(id, screenRect, Rect(capRect), originalText, translated, bgColor, patchSig)
                    )
                    shouldUpdate = true
                }
            }
            if (shouldUpdate) pushOverlaySnapshot()
        }
    }

    private fun filterOutBar(
        blocks: List<TextBlock>,
        zoneCap: Rect,
        scaleX: Float,
        scaleY: Float,
        barRect: Rect?
    ): List<TextBlock> {
        if (barRect == null) return blocks
        return blocks.filter { b ->
            val sr = toScreenRect(b.rect, zoneCap, scaleX, scaleY)
            !barRect.contains(sr.centerX(), sr.centerY())
        }
    }

    private fun toScreenRect(capLocal: Rect, zoneCap: Rect, scaleX: Float, scaleY: Float): Rect = Rect(
        ((capLocal.left + zoneCap.left) * scaleX).toInt(),
        ((capLocal.top + zoneCap.top) * scaleY).toInt(),
        ((capLocal.right + zoneCap.left) * scaleX).toInt(),
        ((capLocal.bottom + zoneCap.top) * scaleY).toInt()
    )

    private fun textSimilarity(a: String, b: String): Float {
        val sa = a.lowercase().filter { it.isLetterOrDigit() }
        val sb = b.lowercase().filter { it.isLetterOrDigit() }
        if (sa == sb) return 1f
        if (sa.length < 2 || sb.length < 2) return 0f
        val setA = HashSet<String>()
        for (i in 0 until sa.length - 1) setA.add(sa.substring(i, i + 2))
        val setB = HashSet<String>()
        for (i in 0 until sb.length - 1) setB.add(sb.substring(i, i + 2))
        var common = 0
        for (g in setA) if (g in setB) common++
        return (2f * common) / (setA.size + setB.size).coerceAtLeast(1)
    }

    private fun computePatchSig(crop: Bitmap, rect: Rect): PatchSig {
        val l = rect.left.coerceIn(0, crop.width - 1)
        val t = rect.top.coerceIn(0, crop.height - 1)
        val r = rect.right.coerceIn(l + 1, crop.width)
        val b = rect.bottom.coerceIn(t + 1, crop.height)
        val cols = 6; val rows = 4
        val grid = IntArray(cols * rows)
        val stepX = ((r - l) / cols).coerceAtLeast(1)
        val stepY = ((b - t) / rows).coerceAtLeast(1)
        var idx = 0; var minL = 255; var maxL = 0
        for (gy in 0 until rows) {
            val y = (t + gy * stepY + stepY / 2).coerceIn(t, b - 1)
            for (gx in 0 until cols) {
                val x = (l + gx * stepX + stepX / 2).coerceIn(l, r - 1)
                val p = crop.getPixel(x, y)
                val lum = (Color.red(p) * 30 + Color.green(p) * 59 + Color.blue(p) * 11) / 100
                grid[idx++] = lum
                if (lum < minL) minL = lum
                if (lum > maxL) maxL = lum
            }
        }
        return PatchSig(grid, maxL - minL)
    }

    private fun isPatchChanged(oldSig: PatchSig, newSig: PatchSig): Boolean {
        var sum = 0
        for (i in oldSig.grid.indices) sum += abs(oldSig.grid[i] - newSig.grid[i])
        val avgDiff = sum / oldSig.grid.size
        val contrastDrop = abs(oldSig.contrast - newSig.contrast)
        return avgDiff >= 17 || (contrastDrop >= 35 && newSig.contrast < 22)
    }

    private fun computeMaskedFingerprint(bmp: Bitmap, exclude: List<Rect>): IntArray {
        val grid = 14
        val out = IntArray(grid * grid) { -1 }
        val stepX = (bmp.width / grid).coerceAtLeast(1)
        val stepY = (bmp.height / grid).coerceAtLeast(1)
        var i = 0
        for (gy in 0 until grid) {
            val y = (gy * stepY + stepY / 2).coerceAtMost(bmp.height - 1)
            for (gx in 0 until grid) {
                val x = (gx * stepX + stepX / 2).coerceAtMost(bmp.width - 1)
                var skip = false
                for (r in exclude) {
                    if (x in (r.left - 8)..(r.right + 8) && y in (r.top - 8)..(r.bottom + 8)) {
                        skip = true; break
                    }
                }
                if (!skip) {
                    val p = bmp.getPixel(x, y)
                    out[i] = (Color.red(p) * 30 + Color.green(p) * 59 + Color.blue(p) * 11) / 100
                }
                i++
            }
        }
        return out
    }

    private fun maskedFpDiff(a: IntArray, b: IntArray): FpDiff {
        var sum = 0; var cnt = 0; var changed = 0
        for (i in a.indices) {
            if (a[i] >= 0 && b[i] >= 0) {
                val d = abs(a[i] - b[i])
                sum += d
                if (d >= 18) changed++
                cnt++
            }
        }
        return FpDiff(if (cnt == 0) 0 else sum / cnt, changed)
    }

    private fun cropSafe(bmp: Bitmap, r: Rect): Bitmap {
        val l = r.left.coerceIn(0, bmp.width - 1)
        val t = r.top.coerceIn(0, bmp.height - 1)
        val w = r.width().coerceIn(1, bmp.width - l)
        val h = r.height().coerceIn(1, bmp.height - t)
        return Bitmap.createBitmap(bmp, l, t, w, h)
    }

    private fun getControlBarRect(): Rect? {
        val bar = controlBar ?: return null
        val loc = IntArray(2)
        bar.getLocationOnScreen(loc)
        return Rect(loc[0] - 12, loc[1] - 12, loc[0] + bar.width + 12, loc[1] + bar.height + 12)
    }

    private fun resizeCapture(sw: Int, sh: Int) {
        applyCaptureDimensions(sw, sh)
        lastUncoveredFp = null
        lastCapturedCopy?.recycle(); lastCapturedCopy = null
        try { imageReader?.close() } catch (_: Exception) {}
        val nr = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 3)
        imageReader = nr
        virtualDisplay?.resize(capW, capH, (resources.displayMetrics.densityDpi * capW / screenW.coerceAtLeast(1)).coerceAtLeast(160))
        virtualDisplay?.surface = nr.surface
    }

    private fun acquireFrameBitmap(useFallback: Boolean): Bitmap? {
        val reader = imageReader ?: return null
        val image = try { reader.acquireLatestImage() } catch (_: Exception) { null }
        if (image == null) {
            return if (useFallback) lastCapturedCopy?.copy(Bitmap.Config.ARGB_8888, false) else null
        }
        return try {
            val plane = image.planes[0]
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * capW
            val raw = Bitmap.createBitmap(capW + rowPadding / pixelStride, capH, Bitmap.Config.ARGB_8888)
            raw.copyPixelsFromBuffer(plane.buffer)
            val clean = if (rowPadding == 0) raw else Bitmap.createBitmap(raw, 0, 0, capW, capH).also { raw.recycle() }
            lastCapturedCopy?.recycle()
            lastCapturedCopy = clean.copy(Bitmap.Config.ARGB_8888, false)
            clean
        } catch (_: Exception) {
            null
        } finally {
            image.close()
        }
    }

    private fun getCurrentScreenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.currentWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }
    }

    private fun shutdown() {
        isRunning = false
        clearAllBlocks()
        scope.cancel()
        try { gameOcr?.close() } catch (_: Exception) {}
        try { ocrExecutor.shutdownNow() } catch (_: Exception) {}
        try { lastCapturedCopy?.recycle() } catch (_: Exception) {}
        try { overlayView?.let { wm.removeView(it) } } catch (_: Exception) {}
        try { controlBar?.let { wm.removeView(it) } } catch (_: Exception) {}
        try { virtualDisplay?.release() } catch (_: Exception) {}
        try { imageReader?.close() } catch (_: Exception) {}
        try { projection?.stop() } catch (_: Exception) {}
        try { bgThread?.quitSafely() } catch (_: Exception) {}
        gameOcr = null; lastCapturedCopy = null; overlayView = null; controlBar = null
        virtualDisplay = null; imageReader = null; projection = null
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        stopSelf()
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }
}
