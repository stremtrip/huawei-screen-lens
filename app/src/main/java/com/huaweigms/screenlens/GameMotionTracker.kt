package com.huaweigms.screenlens

import android.graphics.Rect
import kotlin.math.abs

internal data class LumaGrid(val w: Int, val h: Int, val step: Int, val data: IntArray)

internal data class RingAnchor(
    var cx: Int,
    var cy: Int,
    val relDx: IntArray,
    val relDy: IntArray,
    val lumas: IntArray
)

internal data class MotionEstimate(
    val dxGrid: Int,
    val dyGrid: Int,
    val diff0: Int,
    val bestDiff: Int,
    val changedRatio: Float,
    val moved: Boolean
)

internal data class AnchorTrackResult(
    val alive: Boolean,
    val dxGrid: Int,
    val dyGrid: Int,
    val diff: Int
)

internal object GameMotionTracker {

    fun buildLumaGrid(
        raw: ByteArray,
        capW: Int,
        capH: Int,
        rowStride: Int,
        pixelStride: Int,
        step: Int
    ): LumaGrid {
        val gw = (capW / step).coerceAtLeast(1)
        val gh = (capH / step).coerceAtLeast(1)
        val out = IntArray(gw * gh)
        val maxIdx = raw.size - 3
        for (gy in 0 until gh) {
            val py = gy * step + step / 2
            val rowOff = py * rowStride
            val gRow = gy * gw
            for (gx in 0 until gw) {
                val px = gx * step + step / 2
                val off = rowOff + px * pixelStride
                if (off in 0..maxIdx) {
                    val r = raw[off].toInt() and 0xFF
                    val g = raw[off + 1].toInt() and 0xFF
                    val b = raw[off + 2].toInt() and 0xFF
                    out[gRow + gx] = (r * 77 + g * 150 + b * 29) shr 8
                }
            }
        }
        return LumaGrid(gw, gh, step, out)
    }

    fun sampleRingAnchor(grid: LumaGrid, capRectFull: Rect): RingAnchor {
        val s = grid.step
        val l = (capRectFull.left / s).coerceIn(0, grid.w - 1)
        val r = (capRectFull.right / s).coerceIn(l, grid.w - 1)
        val t = (capRectFull.top / s).coerceIn(0, grid.h - 1)
        val b = (capRectFull.bottom / s).coerceIn(t, grid.h - 1)
        val cx = (l + r) / 2
        val cy = (t + b) / 2

        // Берём 16 точек в «кольце» на 3 клетки (~18px) снаружи плашки — наш оверлей их не закрывает
        val m = 3
        val xL = (l - m).coerceAtLeast(0)
        val xR = (r + m).coerceAtMost(grid.w - 1)
        val yT = (t - m).coerceAtLeast(0)
        val yB = (b + m).coerceAtMost(grid.h - 1)
        val x1 = l + (r - l) / 4
        val x2 = cx
        val x3 = l + (r - l) * 3 / 4
        val y1 = t + (b - t) / 3
        val y2 = t + (b - t) * 2 / 3

        val ptsX = intArrayOf(xL, x1, x2, x3, xR, xL, x1, x2, x3, xR, xL, xL, xR, xR, xL, xR)
        val ptsY = intArrayOf(yT, yT, yT, yT, yT, yB, yB, yB, yB, yB, y1, y2, y1, y2, cy, cy)

        val relDx = IntArray(ptsX.size)
        val relDy = IntArray(ptsX.size)
        val lumas = IntArray(ptsX.size)
        for (i in ptsX.indices) {
            val px = ptsX[i].coerceIn(0, grid.w - 1)
            val py = ptsY[i].coerceIn(0, grid.h - 1)
            relDx[i] = px - cx
            relDy[i] = py - cy
            lumas[i] = grid.data[py * grid.w + px]
        }
        return RingAnchor(cx, cy, relDx, relDy, lumas)
    }

    fun trackSingleAnchor(grid: LumaGrid, anchor: RingAnchor, strict: Boolean): AnchorTrackResult {
        val diff0 = evalRingDiff(grid, anchor, anchor.cx, anchor.cy)
        val keepLimit = if (strict) 13 else 17
        if (diff0 <= keepLimit) {
            return AnchorTrackResult(alive = true, dxGrid = 0, dyGrid = 0, diff = diff0)
        }

        // Проверяем локальный сдвиг кнопки/окна в радиусе +-4 клетки (~24px)
        var bestDx = 0
        var bestDy = 0
        var bestDiff = diff0
        for (dy in -4..4) {
            for (dx in -4..4) {
                if (dx == 0 && dy == 0) continue
                val d = evalRingDiff(grid, anchor, anchor.cx + dx, anchor.cy + dy)
                if (d < bestDiff) {
                    bestDiff = d; bestDx = dx; bestDy = dy
                }
            }
        }

        if ((bestDx != 0 || bestDy != 0) && bestDiff <= 12 && bestDiff <= diff0 - 6) {
            return AnchorTrackResult(alive = true, dxGrid = bestDx, dyGrid = bestDy, diff = bestDiff)
        }
        return AnchorTrackResult(alive = false, dxGrid = 0, dyGrid = 0, diff = diff0)
    }

    private fun evalRingDiff(grid: LumaGrid, anchor: RingAnchor, cx: Int, cy: Int): Int {
        var sum = 0
        var cnt = 0
        val w = grid.w
        val h = grid.h
        val data = grid.data
        for (i in anchor.relDx.indices) {
            val x = cx + anchor.relDx[i]
            val y = cy + anchor.relDy[i]
            if (x in 0 until w && y in 0 until h) {
                sum += abs(data[y * w + x] - anchor.lumas[i])
                cnt++
            }
        }
        return if (cnt < 6) 255 else sum / cnt
    }

    fun estimateGlobalMotion(
        prev: LumaGrid,
        curr: LumaGrid,
        zoneGrid: Rect,
        masks: List<Rect>
    ): MotionEstimate {
        val (diff0, changedRatio) = evalShiftDiff(prev, curr, zoneGrid, masks, 0, 0)
        if (diff0 < 5 && changedRatio < 0.03f) {
            return MotionEstimate(0, 0, diff0, diff0, changedRatio, moved = false)
        }

        var bestDx = 0
        var bestDy = 0
        var bestDiff = diff0

        fun tryShift(dx: Int, dy: Int) {
            val (d, _) = evalShiftDiff(prev, curr, zoneGrid, masks, dx, dy)
            if (d < bestDiff) { bestDiff = d; bestDx = dx; bestDy = dy }
        }

        // Быстрый поиск по вертикальному/горизонтальному скроллу и 2D-панорамированию
        for (dy in -14..14 step 2) if (dy != 0) tryShift(0, dy)
        for (dx in -14..14 step 2) if (dx != 0) tryShift(dx, 0)
        for (dy in -6..6 step 2) {
            for (dx in -6..6 step 2) {
                if (dx != 0 && dy != 0) tryShift(dx, dy)
            }
        }

        // Точное уточнение +-1 клетка вокруг лучшего сдвига
        if (bestDx != 0 || bestDy != 0) {
            val cx = bestDx; val cy = bestDy
            for (dy in (cy - 1)..(cy + 1)) {
                for (dx in (cx - 1)..(cx + 1)) {
                    if (dx != cx || dy != cy) tryShift(dx, dy)
                }
            }
        }

        val moved = (bestDx != 0 || bestDy != 0) &&
            bestDiff <= 13 &&
            bestDiff * 100 <= diff0 * 62 &&
            (diff0 - bestDiff) >= 5

        return MotionEstimate(bestDx, bestDy, diff0, bestDiff, changedRatio, moved)
    }

    private fun evalShiftDiff(
        prev: LumaGrid,
        curr: LumaGrid,
        zone: Rect,
        masks: List<Rect>,
        dx: Int,
        dy: Int
    ): Pair<Int, Float> {
        val w = prev.w
        val h = prev.h
        val xStart = zone.left.coerceIn(0, w - 1)
        val xEnd = zone.right.coerceIn(xStart + 1, w)
        val yStart = zone.top.coerceIn(0, h - 1)
        val yEnd = zone.bottom.coerceIn(yStart + 1, h)

        val pData = prev.data
        val cData = curr.data
        var sum = 0
        var changed = 0
        var cnt = 0

        // Семплируем каждую 3-ю ячейку сетки (около 350 точек -> выполняется < 0.2 мс)
        var y = yStart
        while (y < yEnd) {
            val ny = y + dy
            if (ny in yStart until yEnd) {
                val pRow = y * w
                val cRow = ny * w
                var x = xStart
                while (x < xEnd) {
                    val nx = x + dx
                    if (nx in xStart until xEnd && !isMasked(x, y, masks) && !isMasked(nx, ny, masks)) {
                        val d = abs(pData[pRow + x] - cData[cRow + nx])
                        sum += d
                        if (d >= 18) changed++
                        cnt++
                    }
                    x += 3
                }
            }
            y += 3
        }
        if (cnt < 20) return 255 to 1f
        return (sum / cnt) to (changed.toFloat() / cnt.toFloat())
    }

    private fun isMasked(x: Int, y: Int, masks: List<Rect>): Boolean {
        for (i in masks.indices) {
            val m = masks[i]
            if (x in m.left..m.right && y in m.top..m.bottom) return true
        }
        return false
    }
}
