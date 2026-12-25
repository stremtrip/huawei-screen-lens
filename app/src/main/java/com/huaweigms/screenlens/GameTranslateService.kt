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
    val capRect: Rect, // в координатах полного кадра capW x capH
    val originalText: String,
    val translatedText: String,
    val bgColor: Int,
    var ring: RingAnchor?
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
        private const val GRID_STEP = 6
        @Volatile var isRunning = false
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val trackerExecutor = Executors.newSingleThreadExecutor { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
            r.run()
        }, "GameMotionTracker")
    }
    private val ocrExecutor = Executors.newSingleThreadExecutor { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "GameOcrWorker")
    }
    private val trackerDispatcher = trackerExecutor.asCoroutineDispatcher()
    private val ocrDispatcher = ocrExecutor.asCoroutineDispatcher()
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
    @Volatile private var capW = 720
    @Volatile private var capH = 1600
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

    @Volatile private var cumulativeShiftCapX = 0
    @Volatile private var cumulativeShiftCapY = 0
    @Volatile private var autoMode = true
    @Volatile private var pendingOcr = true
    @Volatile private var forceCleanNext = false
    @Volatile private var lastMotionMs = 0L
    @Volatile private var lastOcrMs = 0L
    private val ocrBusy = AtomicBoolean(false)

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
            "ScreenLensGame", capW, capH,
            (resources.displayMetrics.densityDpi * capW / screenW.coerceAtLeast(1)).coerceAtLeast(160),
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader!!.surface, null, Handler(bgThread!!.looper)
        )

        setupOverlays()
        isRunning = true
        Toast.makeText(this, "Перевод игр v2.1: ${Prefs.ocrLangLabel(prefs.ocrLang)}", Toast.LENGTH_SHORT).show()

        scope.launch(ocrDispatcher) {
            gameOcr = GameOcrSession(this@GameTranslateService, prefs.ocrLang, prefs.targetLang)
            pendingOcr = true
        }

        scope.launch(trackerDispatcher) {
            delay(200)
            while (isActive && isRunning) {
                try { trackerTick() } catch (_: Exception) {}
                delay(60)
            }
        }
        return START_NOT_STICKY
    }

    private fun applyCaptureDimensions(sw: Int, sh: Int) {
        screenW = sw; screenH = sh
        val shortSide = minOf(sw, sh).coerceAtLeast(1)
        val scale = minOf(1.0f, 720f / shortSide.toFloat())
        capW = (sw * scale).toInt().coerceAtLeast(360)
        capH = (sh * scale).toInt().coerceAtLeast(360)
    }

    private fun startGameForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Перевод игр", NotificationManager.IMPORTANCE_LOW))
        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Huawei Screen Lens — Перевод игр")
            .setContentText("Быстрый трекинг и перевод поверх игр активен")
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
                    updateCachedBarRect()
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

        bScan.setOnClickListener { forceCleanNext = true; pendingOcr = true }

        bScan.setOnLongClickListener {
            clearAllBlocks()
            forceCleanNext = true; pendingOcr = true
            Toast.makeText(this, "Очищено, сканирую заново", Toast.LENGTH_SHORT).show()
            true
        }

        bLang.setOnClickListener {
            val idx = gameLangCycle.indexOf(prefs.ocrLang).let { if (it < 0) 0 else it }
            val next = gameLangCycle[(idx + 1) % gameLangCycle.size]
            prefs.ocrLang = next
            bLang.text = Prefs.ocrShortTag(next)
            clearAllBlocks()
            Toast.makeText(this, "OCR: ${Prefs.ocrLangLabel(next)}", Toast.LENGTH_SHORT).show()
            scope.launch(ocrDispatcher) {
                gameOcr?.switchLanguage(next, prefs.targetLang)
                forceCleanNext = true; pendingOcr = true
            }
        }

        bZone.setOnClickListener {
            prefs.gameScanZone = (prefs.gameScanZone + 1) % 3
            bZone.text = zoneSymbol(prefs.gameScanZone)
            clearAllBlocks()
            val label = when (prefs.gameScanZone) {
                1 -> "Зона: низ (диалоги)"
                2 -> "Зона: центр"
                else -> "Зона: весь экран"
            }
            Toast.makeText(this, label, Toast.LENGTH_SHORT).show()
            val (w, h) = getCurrentScreenSize()
            ov.showZoneHint(getScanRect(w, h, prefs.gameScanZone))
            mainHandler.postDelayed({ ov.showZoneHint(null) }, 1100)
            forceCleanNext = true; pendingOcr = true
        }

        bEye.setOnClickListener {
            ov.translationsVisible = !ov.translationsVisible
            bEye.alpha = if (ov.translationsVisible) 1.0f else 0.4f
        }

        bClose.setOnClickListener { shutdown() }

        listOf(dragHandle, bAuto, bScan, bLang, bZone, bEye, bClose).forEach { bar.addView(it) }
        wm.addView(bar, barParams)
        controlBar = bar
        bar.post { updateCachedBarRect() }
    }

    private fun updateCachedBarRect() {
        val bar = controlBar ?: return
        val loc = IntArray(2)
        bar.getLocationOnScreen(loc)
        cachedBarRectScreen = Rect(loc[0] - 10, loc[1] - 10, loc[0] + bar.width + 10, loc[1] + bar.height + 10)
    }

    private fun makePillBtn(label: String, color: Int, sizeSp: Float): TextView {
        val dp = resources.displayMetrics.density
        return TextView(this).apply {
            text = label; setTextColor(color); textSize = sizeSp; gravity = Gravity.CENTER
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
        sceneEpoch.incrementAndGet()
        synchronized(blocksLock) {
            trackedBlocks.clear()
            pendingBlocks.clear()
        }
        prevGrid = null
        mainHandler.post { overlayView?.updateBlocks(emptyList()) }
    }

    private fun pushOverlaySnapshot() {
        val snapshot = synchronized(blocksLock) {
            trackedBlocks.map { TextBlock(Rect(it.screenRect), it.originalText, it.bgColor, it.translatedText) }
        }
        mainHandler.post { overlayView?.updateBlocks(snapshot) }
    }

    private suspend fun trackerTick() {
        val (sw, sh) = withContext(Dispatchers.Main) { getCurrentScreenSize() }
        if (sw != screenW || sh != screenH) {
            clearAllBlocks()
            withContext(Dispatchers.Main) { resizeCapture(sw, sh) }
            delay(120)
            return
        }

        val now = SystemClock.uptimeMillis()
        val hasNew = grabLatestFrameToRaw()
        if (!hasNew && rawNeeded == 0) return

        val zoneCap = getScanRect(capW, capH, prefs.gameScanZone)
        val scaleX = screenW.toFloat() / capW.toFloat()
        val scaleY = screenH.toFloat() / capH.toFloat()

        if (hasNew) {
            val currGrid = synchronized(readerLock) {
                GameMotionTracker.buildLumaGrid(rawBuf, capW, capH, rawRowStride, rawPixelStride, GRID_STEP)
            }
            val currMasksGrid = buildCurrentGridMasks(scaleX, scaleY, GRID_STEP)
            val pGrid = prevGrid

            if (pGrid != null && pGrid.w == currGrid.w && pGrid.h == currGrid.h) {
                val combinedMasks = prevMasksGrid + currMasksGrid
                val zoneGrid = Rect(
                    zoneCap.left / GRID_STEP, zoneCap.top / GRID_STEP,
                    zoneCap.right / GRID_STEP, zoneCap.bottom / GRID_STEP
                )
                val est = GameMotionTracker.estimateGlobalMotion(pGrid, currGrid, zoneGrid, combinedMasks)

                if (est.moved) {
                    val dxCap = est.dxGrid * GRID_STEP
                    val dyCap = est.dyGrid * GRID_STEP
                    val dxScr = (dxCap * scaleX).toInt()
                    val dyScr = (dyCap * scaleY).toInt()
                    cumulativeShiftCapX += dxCap
                    cumulativeShiftCapY += dyCap
                    lastMotionMs = now
                    pendingOcr = true

                    if (shiftAllBlocks(dxCap, dyCap, dxScr, dyScr, est.dxGrid, est.dyGrid, zoneCap)) {
                        pushOverlaySnapshot()
                    }
                } else if (est.diff0 >= 5 || est.changedRatio >= 0.03f) {
                    val bigSwitch = est.changedRatio >= 0.28f || est.diff0 >= 16
                    val changedOverlay = verifyBlockAnchors(currGrid, zoneCap, scaleX, scaleY, strict = bigSwitch)
                    if (changedOverlay) {
                        pushOverlaySnapshot()
                    }
                    if (bigSwitch) {
                        sceneEpoch.incrementAndGet()
                        forceCleanNext = true
                    }
                    pendingOcr = true
                }
            }

            // Подхватываем якоря для свежедобавленных блоков
            synchronized(blocksLock) {
                for (b in trackedBlocks) {
                    if (b.ring == null) b.ring = GameMotionTracker.sampleRingAnchor(currGrid, b.capRect)
                }
            }
            prevGrid = currGrid
            prevMasksGrid = buildCurrentGridMasks(scaleX, scaleY, GRID_STEP)
        }

        val wantOcr = forceCleanNext || (autoMode && pendingOcr && overlayView?.translationsVisible == true)
        if (wantOcr && gameOcr != null && !ocrBusy.get()) {
            val settled = forceCleanNext || (now - lastMotionMs >= 95L && now - lastOcrMs >= 260L)
            if (settled && ocrBusy.compareAndSet(false, true)) {
                val doClean = forceCleanNext
                forceCleanNext = false
                pendingOcr = false
                lastOcrMs = now
                scope.launch(ocrDispatcher) {
                    try {
                        runOcrCycle(doClean)
                    } finally {
                        ocrBusy.set(false)
                    }
                }
            }
        }
    }

    private fun shiftAllBlocks(
        dxCap: Int, dyCap: Int, dxScr: Int, dyScr: Int,
        dxGrid: Int, dyGrid: Int, zoneCap: Rect
    ): Boolean {
        var changed = false
        synchronized(blocksLock) {
            val iter = trackedBlocks.iterator()
            while (iter.hasNext()) {
                val b = iter.next()
                b.capRect.offset(dxCap, dyCap)
                b.screenRect.offset(dxScr, dyScr)
                b.ring?.let { it.cx += dxGrid; it.cy += dyGrid }
                changed = true
                if (!Rect.intersects(b.capRect, zoneCap)) iter.remove()
            }
            val pIter = pendingBlocks.iterator()
            while (pIter.hasNext()) {
                val p = pIter.next()
                p.capRect.offset(dxCap, dyCap)
                p.screenRect.offset(dxScr, dyScr)
                if (!Rect.intersects(p.capRect, zoneCap)) pIter.remove()
            }
        }
        return changed
    }

    private fun verifyBlockAnchors(
        currGrid: LumaGrid, zoneCap: Rect, scaleX: Float, scaleY: Float, strict: Boolean
    ): Boolean {
        var changed = false
        synchronized(blocksLock) {
            val iter = trackedBlocks.iterator()
            while (iter.hasNext()) {
                val b = iter.next()
                val ring = b.ring ?: continue
                val res = GameMotionTracker.trackSingleAnchor(currGrid, ring, strict)
                if (!res.alive) {
                    iter.remove()
                    changed = true
                } else if (res.dxGrid != 0 || res.dyGrid != 0) {
                    val dxCap = res.dxGrid * GRID_STEP
                    val dyCap = res.dyGrid * GRID_STEP
                    b.capRect.offset(dxCap, dyCap)
                    b.screenRect.offset((dxCap * scaleX).toInt(), (dyCap * scaleY).toInt())
                    ring.cx += res.dxGrid
                    ring.cy += res.dyGrid
                    if (!Rect.intersects(b.capRect, zoneCap)) iter.remove()
                    changed = true
                }
            }
        }
        return changed
    }

    private fun buildCurrentGridMasks(scaleX: Float, scaleY: Float, step: Int): List<Rect> {
        val list = ArrayList<Rect>(16)
        synchronized(blocksLock) {
            for (b in trackedBlocks) {
                list.add(
                    Rect(
                        (b.capRect.left - 12) / step, (b.capRect.top - 10) / step,
                        (b.capRect.right + 12) / step, (b.capRect.bottom + 10) / step
                    )
                )
            }
        }
        cachedBarRectScreen?.let { bar ->
            list.add(
                Rect(
                    (bar.left / scaleX).toInt() / step - 1, (bar.top / scaleY).toInt() / step - 1,
                    (bar.right / scaleX).toInt() / step + 1, (bar.bottom / scaleY).toInt() / step + 1
                )
            )
        }
        return list
    }

    private suspend fun runOcrCycle(forceClean: Boolean) {
        val ocr = gameOcr ?: return
        val startSession = sessionEpoch.get()
        val startScene = sceneEpoch.get()
        val startShiftX = cumulativeShiftCapX
        val startShiftY = cumulativeShiftCapY

        val scaleX = screenW.toFloat() / capW.toFloat()
        val scaleY = screenH.toFloat() / capH.toFloat()
        val barRect = cachedBarRectScreen
        val hasExisting = synchronized(blocksLock) { trackedBlocks.isNotEmpty() }

        val fullBmp: Bitmap = if (forceClean && hasExisting) {
            captureCleanFrameWithoutOverlay() ?: return
        } else {
            rawToBitmapCopy() ?: return
        }

        val zoneCap = getScanRect(fullBmp.width, fullBmp.height, prefs.gameScanZone)
        val crop = cropSafe(fullBmp, zoneCap)
        fullBmp.recycle()

        val barCapLocal = barRect?.let {
            Rect(
                ((it.left / scaleX) - zoneCap.left).toInt(),
                ((it.top / scaleY) - zoneCap.top).toInt(),
                ((it.right / scaleX) - zoneCap.left).toInt(),
                ((it.bottom / scaleY) - zoneCap.top).toInt()
            )
        }

        val activeMasksLocal = if (forceClean) {
            if (barCapLocal != null) listOf(barCapLocal) else emptyList()
        } else {
            val masks = synchronized(blocksLock) {
                val l = ArrayList<Rect>(trackedBlocks.size + pendingBlocks.size + 1)
                for (b in trackedBlocks) l.add(inflatedLocalMask(b.capRect, zoneCap))
                for (p in pendingBlocks) l.add(inflatedLocalMask(p.capRect, zoneCap))
                l
            }
            if (barCapLocal != null) masks + barCapLocal else masks
        }

        val rawDetected = try { ocr.recognizeBlocks(crop, activeMasksLocal) } catch (_: Exception) { emptyList() }
        crop.recycle()

        if (!isRunning || sessionEpoch.get() != startSession || sceneEpoch.get() != startScene) return

        val detected = rawDetected.filter { b ->
            if (barRect == null) true
            else {
                val sr = toScreenRect(b.rect, zoneCap, scaleX, scaleY)
                !barRect.contains(sr.centerX(), sr.centerY())
            }
        }

        val candidates = if (forceClean && hasExisting) {
            reconcileAfterClean(detected, zoneCap, scaleX, scaleY)
        } else {
            detected.filter { cand ->
                val sr = toScreenRect(cand.rect, zoneCap, scaleX, scaleY)
                synchronized(blocksLock) {
                    trackedBlocks.none { rectsNearOrOverlap(it.screenRect, sr, 8) } &&
                        pendingBlocks.none { rectsNearOrOverlap(it.screenRect, sr, 8) }
                }
            }
        }

        if (candidates.isEmpty()) return

        // Мгновенно показываем то, что уже в кэше/словаре, а остальное отправляем короткими пачками по 4
        val target = prefs.targetLang
        val toFetch = mutableListOf<PendingBlock>()
        var addedInstant = false

        val dShiftCapX = cumulativeShiftCapX - startShiftX
        val dShiftCapY = cumulativeShiftCapY - startShiftY
        val dShiftScrX = (dShiftCapX * scaleX).toInt()
        val dShiftScrY = (dShiftCapY * scaleY).toInt()

        for (cand in candidates) {
            val capFull = Rect(
                cand.rect.left + zoneCap.left + dShiftCapX,
                cand.rect.top + zoneCap.top + dShiftCapY,
                cand.rect.right + zoneCap.left + dShiftCapX,
                cand.rect.bottom + zoneCap.top + dShiftCapY
            )
            val sr = toScreenRect(cand.rect, zoneCap, scaleX, scaleY).apply { offset(dShiftScrX, dShiftScrY) }
            val (hit, cachedVal) = Translator.getCachedGameTranslation(cand.originalText, target)
            if (hit) {
                if (!cachedVal.isNullOrBlank()) {
                    val anchor = prevGrid?.let { GameMotionTracker.sampleRingAnchor(it, capFull) }
                    synchronized(blocksLock) {
                        trackedBlocks.removeAll { OcrEngine.overlapRatio(it.screenRect, sr) > 0.28f }
                        trackedBlocks.add(
                            TrackedBlock(idGen.getAndIncrement(), sr, capFull, cand.originalText, cachedVal, cand.bgColor, anchor)
                        )
                    }
                    addedInstant = true
                }
            } else {
                val pb = PendingBlock(idGen.getAndIncrement(), sr, capFull, cand.originalText, cand.bgColor)
                synchronized(blocksLock) { pendingBlocks.add(pb) }
                toFetch.add(pb)
            }
        }

        if (addedInstant) pushOverlaySnapshot()

        for (chunk in toFetch.chunked(4)) {
            val chunkStartShiftX = cumulativeShiftCapX
            val chunkStartShiftY = cumulativeShiftCapY
            scope.launch(Dispatchers.IO) {
                val results = try {
                    Translator.translateGameBatch(chunk.map { it.originalText }, target)
                } catch (_: Exception) {
                    List(chunk.size) { null }
                }

                val stale = !isRunning || sessionEpoch.get() != startSession || sceneEpoch.get() != startScene
                var updated = false
                val shiftDxCap = cumulativeShiftCapX - chunkStartShiftX
                val shiftDyCap = cumulativeShiftCapY - chunkStartShiftY
                val shiftDxScr = (shiftDxCap * scaleX).toInt()
                val shiftDyScr = (shiftDyCap * scaleY).toInt()

                synchronized(blocksLock) {
                    for (i in chunk.indices) {
                        val pb = chunk[i]
                        pendingBlocks.removeAll { it.id == pb.id }
                        val tr = results[i]
                        if (!stale && !tr.isNullOrBlank()) {
                            val finalCap = Rect(pb.capRect).apply { offset(shiftDxCap, shiftDyCap) }
                            val finalScr = Rect(pb.screenRect).apply { offset(shiftDxScr, shiftDyScr) }
                            if (Rect.intersects(finalCap, zoneCap)) {
                                val anchor = prevGrid?.let { GameMotionTracker.sampleRingAnchor(it, finalCap) }
                                trackedBlocks.removeAll { OcrEngine.overlapRatio(it.screenRect, finalScr) > 0.28f }
                                trackedBlocks.add(
                                    TrackedBlock(pb.id, finalScr, finalCap, pb.originalText, tr, pb.bgColor, anchor)
                                )
                                updated = true
                            }
                        }
                    }
                }
                if (updated) pushOverlaySnapshot()
            }
        }
    }

    private fun reconcileAfterClean(
        detected: List<TextBlock>, zoneCap: Rect, scaleX: Float, scaleY: Float
    ): List<TextBlock> {
        val detScr = detected.map { it to toScreenRect(it.rect, zoneCap, scaleX, scaleY) }
        val consumed = BooleanArray(detScr.size)
        var changed = false

        synchronized(blocksLock) {
            val iter = trackedBlocks.iterator()
            while (iter.hasNext()) {
                val ex = iter.next()
                var bestIdx = -1
                var bestOv = 0.22f
                for (i in detScr.indices) {
                    if (consumed[i]) continue
                    val ov = OcrEngine.overlapRatio(ex.screenRect, detScr[i].second)
                    if (ov > bestOv) { bestOv = ov; bestIdx = i }
                }
                if (bestIdx >= 0 && textSimilarity(ex.originalText, detScr[bestIdx].first.originalText) >= 0.65f) {
                    consumed[bestIdx] = true
                } else {
                    iter.remove()
                    changed = true
                }
            }
        }
        if (changed) pushOverlaySnapshot()

        val fresh = mutableListOf<TextBlock>()
        for (i in detScr.indices) if (!consumed[i]) fresh.add(detScr[i].first)
        return fresh
    }

    private suspend fun captureCleanFrameWithoutOverlay(): Bitmap? {
        drainReader()
        withContext(Dispatchers.Main) { overlayView?.visibility = View.GONE }
        delay(55)
        var got = false
        for (attempt in 0 until 7) {
            if (grabLatestFrameToRaw()) { got = true; break }
            delay(18)
        }
        withContext(Dispatchers.Main) {
            if (overlayView?.hasVisibleContent() == true) overlayView?.visibility = View.VISIBLE
        }
        return if (got) rawToBitmapCopy() else null
    }

    private fun drainReader() {
        synchronized(readerLock) {
            try { imageReader?.acquireLatestImage()?.close() } catch (_: Exception) {}
        }
    }

    private fun grabLatestFrameToRaw(): Boolean {
        synchronized(readerLock) {
            val reader = imageReader ?: return false
            val image = try { reader.acquireLatestImage() } catch (_: Exception) { null } ?: return false
            return try {
                val plane = image.planes[0]
                val buf = plane.buffer
                val rem = buf.remaining()
                val rStride = plane.rowStride
                val pStride = plane.pixelStride
                val rowPixels = (rStride / pStride).coerceAtLeast(capW)
                val needed = rowPixels * capH * 4
                val alloc = maxOf(rem, needed)
                if (rawBuf.size < alloc) rawBuf = ByteArray(alloc)
                buf.get(rawBuf, 0, rem)
                rawNeeded = needed
                rawRowStride = rStride
                rawPixelStride = pStride
                true
            } catch (_: Exception) {
                false
            } finally {
                image.close()
            }
        }
    }

    private fun rawToBitmapCopy(): Bitmap? {
        val copy: ByteArray
        val needed: Int
        val rStride: Int
        val pStride: Int
        val w: Int
        val h: Int
        synchronized(readerLock) {
            if (rawNeeded <= 0 || rawRowStride <= 0) return null
            needed = rawNeeded; rStride = rawRowStride; pStride = rawPixelStride; w = capW; h = capH
            copy = rawBuf.copyOf(needed)
        }
        return try {
            val rowPixels = (rStride / pStride).coerceAtLeast(w)
            val raw = Bitmap.createBitmap(rowPixels, h, Bitmap.Config.ARGB_8888)
            raw.copyPixelsFromBuffer(ByteBuffer.wrap(copy, 0, needed))
            if (rowPixels == w) raw else Bitmap.createBitmap(raw, 0, 0, w, h).also { raw.recycle() }
        } catch (_: Exception) {
            null
        }
    }

    private fun inflatedLocalMask(capFull: Rect, zoneCap: Rect): Rect {
        val padX = 16
        val padY = (capFull.height() * 0.40f).toInt().coerceIn(12, 34)
        return Rect(
            (capFull.left - zoneCap.left - padX).coerceAtLeast(0),
            (capFull.top - zoneCap.top - padY).coerceAtLeast(0),
            (capFull.right - zoneCap.left + padX).coerceAtMost(zoneCap.width()),
            (capFull.bottom - zoneCap.top + padY).coerceAtMost(zoneCap.height())
        )
    }

    private fun rectsNearOrOverlap(a: Rect, b: Rect, margin: Int): Boolean {
        val exp = Rect(a.left - margin, a.top - margin, a.right + margin, a.bottom + margin)
        return OcrEngine.overlapRatio(exp, b) > 0.15f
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

    private fun cropSafe(bmp: Bitmap, r: Rect): Bitmap {
        val l = r.left.coerceIn(0, bmp.width - 1); val t = r.top.coerceIn(0, bmp.height - 1)
        val w = r.width().coerceIn(1, bmp.width - l); val h = r.height().coerceIn(1, bmp.height - t)
        return Bitmap.createBitmap(bmp, l, t, w, h)
    }

    private fun resizeCapture(sw: Int, sh: Int) {
        synchronized(readerLock) {
            applyCaptureDimensions(sw, sh)
            rawNeeded = 0
            prevGrid = null
            try { imageReader?.close() } catch (_: Exception) {}
            val nr = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 3)
            imageReader = nr
            virtualDisplay?.resize(
                capW, capH, (resources.displayMetrics.densityDpi * capW / screenW.coerceAtLeast(1)).coerceAtLeast(160)
            )
            virtualDisplay?.surface = nr.surface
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
        try { trackerExecutor.shutdownNow() } catch (_: Exception) {}
        try { ocrExecutor.shutdownNow() } catch (_: Exception) {}
        try { overlayView?.let { wm.removeView(it) } } catch (_: Exception) {}
        try { controlBar?.let { wm.removeView(it) } } catch (_: Exception) {}
        synchronized(readerLock) {
            try { virtualDisplay?.release() } catch (_: Exception) {}
            try { imageReader?.close() } catch (_: Exception) {}
            try { projection?.stop() } catch (_: Exception) {}
            virtualDisplay = null; imageReader = null; projection = null
        }
        try { bgThread?.quitSafely() } catch (_: Exception) {}
        gameOcr = null; overlayView = null; controlBar = null
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        stopSelf()
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }
}
