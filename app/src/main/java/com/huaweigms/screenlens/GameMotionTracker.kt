package com.huaweigms.screenlens

import android.graphics.Rect
import java.nio.ByteBuffer
import kotlin.math.abs

internal data class LumaGrid(val w: Int, val h: Int, val step: Int, val data: IntArray)

internal data class MotionEstimate(
    val dxGrid: Int,
    val dyGrid: Int,
    val diff0: Int,
    val bestDiff: Int,
    val changedRatio: Float,
    val moved: Boolean,
    val sampleCount: Int
)

internal object GameMotionTracker {

    // Чтение сетки яркости напрямую из ByteBuffer (0 аллокаций, ~0.5 мс на кадр при step=6)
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

    // Быстрый трекер движения по зоне с защитой от масок оверлея (до +-44 клеток = +-264 cap-px за кадр)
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

        val stepX = ((xEnd - xStart) / 16).coerceIn(2, 5)
        val stepY = ((yEnd - yStart) / 15).coerceIn(2, 5)

        var y = yStart
        while (y < yEnd) {
            val row = y * w
            var x = xStart
            while (x < xEnd) {
                if (!isMasked(x, y, masks)) {
                    if (allCnt < allX.size) { allX[allCnt] = x; allY[allCnt] = y; allCnt++ }
                    val grad = abs(pData[row + x + 1] - pData[row + x - 1]) + abs(pData[row + w + x] - pData[row - w + x])
                    if (grad >= 12 && edgeCnt < edgeX.size) { edgeX[edgeCnt] = x; edgeY[edgeCnt] = y; edgeCnt++ }
                }
                x += stepX
            }
            y += stepY
        }

        val ptsX = if (edgeCnt >= 14) edgeX else allX
        val ptsY = if (edgeCnt >= 14) edgeY else allY
        val ptsCnt = if (edgeCnt >= 14) edgeCnt else allCnt
        if (ptsCnt < 8) return MotionEstimate(0, 0, 0, 0, 0f, moved = false, sampleCount = ptsCnt)

        fun evalShift(dx: Int, dy: Int): Pair<Int, Float> {
            var sum = 0; var changed = 0; var cnt = 0
            for (i in 0 until ptsCnt) {
                val px = ptsX[i]; val py = ptsY[i]
                val nx = px + dx; val ny = py + dy
                if (nx in xStart until xEnd && ny in yStart until yEnd && !isMasked(nx, ny, masks)) {
                    val d = abs(pData[py * w + px] - cData[ny * w + nx])
                    sum += d
                    if (d >= 15) changed++
                    cnt++
                }
            }
            if (cnt < 6) return 255 to 1f
            return (sum / cnt) to (changed.toFloat() / cnt.toFloat())
        }

        val (diff0, changedRatio) = evalShift(0, 0)
        if (diff0 < 2 && changedRatio < 0.015f) {
            return MotionEstimate(0, 0, diff0, diff0, changedRatio, moved = false, sampleCount = ptsCnt)
        }

        var bestDx = 0; var bestDy = 0; var bestDiff = diff0
        fun tryShift(dx: Int, dy: Int) {
            val (d, _) = evalShift(dx, dy)
            if (d < bestDiff) { bestDiff = d; bestDx = dx; bestDy = dy }
        }

        if (hintDx != 0 || hintDy != 0) {
            for (dy in (hintDy - 4)..(hintDy + 4) step 2) {
                for (dx in (hintDx - 4)..(hintDx + 4) step 2) tryShift(dx, dy)
            }
        }

        if (bestDiff > 7 || (bestDx == 0 && bestDy == 0)) {
            for (dy in -44..44 step 3) if (dy != 0) tryShift(0, dy)
            for (dx in -44..44 step 3) if (dx != 0) tryShift(dx, 0)
            for (dy in -18..18 step 4) {
                for (dx in -18..18 step 4) {
                    if (dx != 0 && dy != 0) tryShift(dx, dy)
                }
            }
        }

        if (bestDx != 0 || bestDy != 0) {
            val bx = bestDx; val by = bestDy
            for (dy in (by - 2)..(by + 2)) {
                for (dx in (bx - 2)..(bx + 2)) tryShift(dx, dy)
            }
        }

        val moved = (bestDx != 0 || bestDy != 0) &&
            bestDiff <= 15 &&
            bestDiff * 100 <= diff0 * 74 &&
            (diff0 - bestDiff) >= 3

        return MotionEstimate(bestDx, bestDy, diff0, bestDiff, changedRatio, moved, ptsCnt)
    }

    private fun isMasked(x: Int, y: Int, masks: List<Rect>): Boolean {
        for (i in masks.indices) {
            val m = masks[i]
            if (x in m.left..m.right && y in m.top..m.bottom) return true
        }
        return false
    }
}
