package com.adnote.ink

import com.adnote.model.InkPoint
import kotlin.math.hypot

/**
 * 速度自适应手写采样点平滑滤波器（Velocity-Adaptive Low-Pass Filter）。
 *
 * 针对墨水屏电磁笔/电容笔特性：
 * - 低速精写小字时滤除数字化仪阶梯锯齿抖动（Jitter），消除笔画边缘毛刺；
 * - 高速挥毫连笔时动态提高跟随权重（接近 1.0），保证弧线饱满不向内塌陷；
 * - 严格锚定起笔首点与收笔末点坐标，绝不造成落笔偏移或收笔短缺；
 * - 平滑压感突变毛刺，避免单帧压感跳变导致笔画粗细出现竹节状疙瘩。
 */
object InkFilter {

    fun smooth(points: List<InkPoint>): List<InkPoint> {
        if (points.size <= 2) return points

        val out = ArrayList<InkPoint>(points.size)
        var prevRaw = points[0]
        var smoothX = prevRaw.x
        var smoothY = prevRaw.y
        var smoothP = prevRaw.pressure
        out += prevRaw

        for (i in 1 until points.lastIndex) {
            val cur = points[i]
            val dx = cur.x - prevRaw.x
            val dy = cur.y - prevRaw.y
            val dist = hypot(dx, dy)
            // 过滤掉距离极近的微颤重复采样点（< 0.35px）
            if (dist < 0.35f) continue

            val dt = (cur.t - prevRaw.t).coerceIn(1L, 50L).toFloat()
            val velocity = dist / dt // px / ms

            // 速度越慢平滑越强（0.48），速度越快越紧跟原始轨迹（最高 0.92）
            val alphaPos = (0.48f + (velocity / 2.2f) * 0.44f).coerceIn(0.48f, 0.92f)
            smoothX += alphaPos * (cur.x - smoothX)
            smoothY += alphaPos * (cur.y - smoothY)
            smoothP = (0.62f * cur.pressure + 0.38f * smoothP).coerceIn(0.05f, 1f)

            out += InkPoint(
                x = smoothX,
                y = smoothY,
                pressure = smoothP,
                t = cur.t,
                tilt = cur.tilt,
            )
            prevRaw = cur
        }

        val last = points.last()
        if (out.last().x != last.x || out.last().y != last.y) {
            // 末点压感平滑收尾，坐标严格落在真实提笔处
            val endP = (0.55f * last.pressure + 0.45f * smoothP).coerceIn(0.05f, 1f)
            out += last.copy(pressure = endP)
        }
        return out
    }
}
