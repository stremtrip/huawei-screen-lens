package com.huaweigms.screenlens

import android.graphics.Rect
import java.nio.ByteBuffer
import kotlin.math.abs

internal data class LumaGrid(val w: Int, val h: Int, val step: Int, val data: IntArray)

internal data class FeatureAnchor(
    var cx: Int,
    var cy: Int,
    val relDx: IntArray,
    val relDy: IntArray,
    val lumas: IntArray,
    val hasEdges: Boolean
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

    // Чтение сетки яркости напрямую из ByteBuffer (без копирования 4-5 МБ кадра на каждом тике!)
    fun buildLumaGridFromBuffer(
        buf: ByteBuffer,
        capW: Int,
        capH: Int,
        rowStride: Int,
        pixelStride: Int,
        step: Int,
        reuse: IntArray? = null
    ): LumaGrid {
        val gw = (capW / step).coerceAtLeast(1)
        val gh = (capH / step).coerceAtLeast(1)
        val total = gw * gh
        val out = if (reuse != null && reuse.size == total) reuse else IntArray(total)
        val limit = buf.limit() - 3
        val half = step shr 1
        for (gy in 0 until gh) {
            val rowOff = (gy * step + half) * rowStride
            val gRow = gy * gw
            for (gx in 0 until gw) {
                val off = rowOff + (gx * step + half) * pixelStride
                if (off in 0..limit) {
                    val r = buf.get(off).toInt() and 0xFF
                    val g = buf.get(off + 1).toInt() and 0xFF
                    val b = buf.get(off + 2).toInt() and 0xFF
                    out[gRow + gx] = (r * 77 + g * 150 + b * 29) shr 8
                }
            }
        }
        return LumaGrid(gw, gh, step, out)
    }

    fun sampleFeatureAnchor(grid: LumaGrid, capRectFull: Rect, masks: List<Rect>): FeatureAnchor {
        val s = grid.step
        val l = (capRectFull.left / s).coerceIn(1, grid.w - 2)
        val r = (capRectFull.right / s).coerceIn(l, grid.w - 2)
        val t = (capRectFull.top / s).coerceIn(1, grid.h - 2)
        val b = (capRectFull.bottom / s).coerceIn(t, grid.h - 2)
        val cx = (l + r) / 2
        val cy = (t + b) / 2

        val inner = Rect(l - 2, t - 2, r + 2, b + 2)
        val outerL = (l - 12).coerceAtLeast(1)
        val outerR = (r + 12).coerceAtMost(grid.w - 2)
        val outerT = (t - 10).coerceAtLeast(1)
        val outerB = (b + 10).coerceAtMost(grid.h - 2)

        val edgePts = ArrayList<Int>(32)
        val w = grid.w
        val d = grid.data

        var y = outerT
        while (y <= outerB) {
            var x = outerL
            while (x <= outerR) {
                if (!(x in inner.left..inner.right && y in inner.top..inner.bottom) && !isMasked(x, y, masks)) {
                    val row = y * w
                    val grad = abs(d[row + x + 1] - d[row + x - 1]) + abs(d[row + w + x] - d[row - w + x])
                    if (grad >= 16) edgePts.add((grad shl 20) or (y shl 10) or x)
                }
                x += 2
            }
            y += 2
        }

        if (edgePts.size >= 8) {
            edgePts.sortDescending()
            val count = minOf(16, edgePts.size)
            val relDx = IntArray(count); val relDy = IntArray(count); val lumas = IntArray(count)
            for (i in 0 until count) {
                val packed = edgePts[i]
                val px = packed and 0x3FF; val py = (packed shr 10) and 0x3FF
                relDx[i] = px - cx; relDy[i] = py - cy; lumas[i] = d[py * w + px]
            }
            return FeatureAnchor(cx, cy, relDx, relDy, lumas, hasEdges = true)
        }

        val m = 4
        val xL = (l - m).coerceAtLeast(0); val xR = (r + m).coerceAtMost(grid.w - 1)
        val yT = (t - m).coerceAtLeast(0); val yB = (b + m).coerceAtMost(grid.h - 1)
        val ptsX = intArrayOf(xL, cx, xR, xL, cx, xR, xL, xR)
        val ptsY = intArrayOf(yT, yT, yT, yB, yB, yB, cy, cy)
        val relDx = IntArray(ptsX.size); val relDy = IntArray(ptsX.size); val lumas = IntArray(ptsX.size)
        for (i in ptsX.indices) {
            relDx[i] = ptsX[i] - cx; relDy[i] = ptsY[i] - cy; lumas[i] = d[ptsY[i] * w + ptsX[i]]
        }
        return FeatureAnchor(cx, cy, relDx, relDy, lumas, hasEdges = false)
    }

    fun trackSingleAnchor(grid: LumaGrid, anchor: FeatureAnchor, strict: Boolean): AnchorTrackResult {
        val diff0 = evalAnchorDiff(grid, anchor, anchor.cx, anchor.cy)
        val keepLimit = if (strict) 12 else 17
        if (diff0 <= keepLimit) return AnchorTrackResult(alive = true, dxGrid = 0, dyGrid = 0, diff = diff0)
        if (!anchor.hasEdges) return AnchorTrackResult(alive = false, dxGrid = 0, dyGrid = 0, diff = diff0)

        var bestDx = 0; var bestDy = 0; var bestDiff = diff0
        for (dy in -12..12 step 2) {
            for (dx in -12..12 step 2) {
                if (dx == 0 && dy == 0) continue
                val d = evalAnchorDiff(grid, anchor, anchor.cx + dx, anchor.cy + dy)
                if (d < bestDiff) { bestDiff = d; bestDx = dx; bestDy = dy }
            }
        }
        if (bestDx != 0 || bestDy != 0) {
            val cx0 = bestDx; val cy0 = bestDy
            for (dy in (cy0 - 1)..(cy0 + 1)) {
                for (dx in (cx0 - 1)..(cx0 + 1)) {
                    val d = evalAnchorDiff(grid, anchor, anchor.cx + dx, anchor.cy + dy)
                    if (d < bestDiff) { bestDiff = d; bestDx = dx; bestDy = dy }
                }
            }
        }
        if ((bestDx != 0 || bestDy != 0) && bestDiff <= 14 && bestDiff <= diff0 - 5) {
            return AnchorTrackResult(alive = true, dxGrid = bestDx, dyGrid = bestDy, diff = bestDiff)
        }
        return AnchorTrackResult(alive = false, dxGrid = 0, dyGrid = 0, diff = diff0)
    }

    private fun evalAnchorDiff(grid: LumaGrid, anchor: FeatureAnchor, cx: Int, cy: Int): Int {
        var sum = 0; var cnt = 0
        val w = grid.w; val h = grid.h; val data = grid.data
        for (i in anchor.relDx.indices) {
            val x = cx + anchor.relDx[i]; val y = cy + anchor.relDy[i]
            if (x in 0 until w && y in 0 until h) {
                sum += abs(data[y * w + x] - anchor.lumas[i])
                cnt++
            }
        }
        return if (cnt < 5) 255 else sum / cnt
    }

    // Сверхбыстрый 1D+2D трекер: ловит свайпы до +-56 клеток (+-224px за 16 мс!) за ~1 мс
    fun estimateRegionMotion(
        prev: LumaGrid,
        curr: LumaGrid,
        region: Rect,
        masks: List<Rect>,
        hintDx: Int = 0,
        hintDy: Int = 0
    ): MotionEstimate {
        val w = prev.w; val h = prev.h
        val xStart = region.left.coerceIn(1, w - 2)
        val xEnd = region.right.coerceIn(xStart + 2, w - 1)
        val yStart = region.top.coerceIn(1, h - 2)
        val yEnd = region.bottom.coerceIn(yStart + 2, h - 1)

        val pData = prev.data
        val cData = curr.data

        val edgeX = IntArray(180); val edgeY = IntArray(180); var edgeCnt = 0
        val allX = IntArray(180); val allY = IntArray(180); var allCnt = 0

        val stepX = ((xEnd - xStart) / 16).coerceIn(2, 7)
        val stepY = ((yEnd - yStart) / 14).coerceIn(2, 7)

        var y = yStart
        while (y < yEnd) {
            val row = y * w
            var x = xStart
            while (x < xEnd) {
                if (!isMasked(x, y, masks)) {
                    if (allCnt < allX.size) { allX[allCnt] = x; allY[allCnt] = y; allCnt++ }
                    val grad = abs(pData[row + x + 1] - pData[row + x - 1]) + abs(pData[row + w + x] - pData[row - w + x])
                    if (grad >= 14 && edgeCnt < edgeX.size) { edgeX[edgeCnt] = x; edgeY[edgeCnt] = y; edgeCnt++ }
                }
                x += stepX
            }
            y += stepY
        }

        val ptsX = if (edgeCnt >= 16) edgeX else allX
        val ptsY = if (edgeCnt >= 16) edgeY else allY
        val ptsCnt = if (edgeCnt >= 16) edgeCnt else allCnt
        if (ptsCnt < 10) return MotionEstimate(0, 0, 0, 0, 0f, moved = false)

        fun evalShift(dx: Int, dy: Int): Pair<Int, Float> {
            var sum = 0; var changed = 0; var cnt = 0
            for (i in 0 until ptsCnt) {
                val px = ptsX[i]; val py = ptsY[i]
                val nx = px + dx; val ny = py + dy
                if (nx in xStart until xEnd && ny in yStart until yEnd && !isMasked(nx, ny, masks)) {
                    val d = abs(pData[py * w + px] - cData[ny * w + nx])
                    sum += d
                    if (d >= 14) changed++
                    cnt++
                }
            }
            if (cnt < 8) return 255 to 1f
            return (sum / cnt) to (changed.toFloat() / cnt.toFloat())
        }

        val (diff0, changedRatio) = evalShift(0, 0)
        if (diff0 < 2 && changedRatio < 0.02f) {
            return MotionEstimate(0, 0, diff0, diff0, changedRatio, moved = false)
        }

        var bestDx = 0; var bestDy = 0; var bestDiff = diff0
        fun tryShift(dx: Int, dy: Int) {
            val (d, _) = evalShift(dx, dy)
            if (d < bestDiff) { bestDiff = d; bestDx = dx; bestDy = dy }
        }

        // 1) Сначала проверяем предсказание скорости с прошлого кадра (мгновенный захват инерции скролла)
        if (hintDx != 0 || hintDy != 0) {
            for (dy in (hintDy - 4)..(hintDy + 4) step 2) {
                for (dx in (hintDx - 4)..(hintDx + 4) step 2) tryShift(dx, dy)
            }
        }

        // 2) Широкий быстрый 1D-поиск по вертикали и горизонтали до +-56 клеток (+-224px за кадр!)
        if (bestDiff > 7 || (bestDx == 0 && bestDy == 0)) {
            for (dy in -56..56 step 4) if (dy != 0) tryShift(0, dy)
            for (dx in -56..56 step 4) if (dx != 0) tryShift(dx, 0)
            // 2D-диагонали для свободного перемещения камеры/карты (как в стратегиях)
            for (dy in -20..20 step 5) {
                for (dx in -20..20 step 5) {
                    if (dx != 0 && dy != 0) tryShift(dx, dy)
                }
            }
        }

        // 3) Точная доводка до 1 клетки (4px)
        if (bestDx != 0 || bestDy != 0) {
            val bx = bestDx; val by = bestDy
            for (dy in (by - 2)..(by + 2) step 2) {
                for (dx in (bx - 2)..(bx + 2) step 2) tryShift(dx, dy)
            }
            val fx = bestDx; val fy = bestDy
            for (dy in (fy - 1)..(fy + 1)) {
                for (dx in (fx - 1)..(fx + 1)) tryShift(dx, dy)
            }
        }

        val moved = (bestDx != 0 || bestDy != 0) &&
            bestDiff <= 15 &&
            bestDiff * 100 <= diff0 * 74 &&
            (diff0 - bestDiff) >= 3

        return MotionEstimate(bestDx, bestDy, diff0, bestDiff, changedRatio, moved)
    }

    private fun isMasked(x: Int, y: Int, masks: List<Rect>): Boolean {
        for (i in masks.indices) {
            val m = masks[i]
            if (x in m.left..m.right && y in m.top..m.bottom) return true
        }
        return false
    }
}
