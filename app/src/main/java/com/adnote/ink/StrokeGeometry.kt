package com.adnote.ink

import com.adnote.model.InkPoint
import com.adnote.model.PenType
import com.adnote.model.Stroke
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * 把一条手写笔画转换成可填充的高精度轮廓多边形（2.0 笔锋与折角增强版）。
 *
 * 核心升级：
 * 1. 折角圆弧过渡（Corner Bevel/Fan）：当检测到汉字「折、钩、撇」急转弯（切线夹角 > ~68°）时，
 *    自动在外侧插入扇形中分法线过渡点、内侧抑制反向穿插，彻底根治旧版多边形自交扭成「蝴蝶结/狗牙」的缺陷；
 * 2. 真实弧长与末速度出锋：毛笔两端按物理弧长平滑收尖；钢笔在快速撇捺收笔时自然出锋，告别呆板火柴棍；
 * 3. 屏幕（Canvas）与 SVG 导出共用同一份几何计算，保证端云外观一致。
 */
object StrokeGeometry {

    data class Pt(val x: Float, val y: Float)

    /** 毛笔起笔/收笔收细覆盖的采样点数基准（兼容测试）。 */
    private const val TAPER_POINTS = 6

    /** 压感映射到宽度倍率（钢笔）：轻压 0.4 倍，重压 1.2 倍。 */
    fun widthAt(base: Float, pressure: Float): Float =
        base * PenType.FOUNTAIN.widthFactor(pressure)

    /** 按笔型计算某个压感下的笔宽。 */
    fun widthAt(stroke: Stroke, pressure: Float): Float =
        stroke.width * stroke.pen.widthFactor(pressure)

    /**
     * 返回轮廓多边形的顶点（左侧正向 + 右侧反向）。
     * 单点笔画返回空列表，由调用方画成圆点。等宽笔（马克笔、荧光笔）应改用 [centerline] 描边。
     */
    fun outline(stroke: Stroke): List<Pt> {
        val pts = dedupe(stroke.points)
        if (pts.size < 2) return emptyList()

        // 预计算累计物理弧长，用于与设备报点率无关的自然笔锋收尖
        val cumLen = FloatArray(pts.size)
        for (i in 1 until pts.size) {
            cumLen[i] = cumLen[i - 1] + hypot(pts[i].x - pts[i - 1].x, pts[i].y - pts[i - 1].y)
        }
        val totalLen = cumLen.last()
        val exitFlickFactor = computeExitFlick(pts)

        val left = ArrayList<Pt>(pts.size + 8)
        val right = ArrayList<Pt>(pts.size + 8)

        for (i in pts.indices) {
            var half = widthAt(stroke, pts[i].pressure) / 2f * tiltFactor(stroke.pen, pts[i].tilt)
            if (stroke.pen.taper) {
                half *= min(taperFactor(i, pts.size), arcTaperFactor(cumLen[i], totalLen, stroke.width * 3.2f, 0.20f))
            } else if (stroke.pen == PenType.FOUNTAIN && pts.size >= 5 && totalLen > stroke.width * 4f) {
                // 钢笔真实笔锋：起笔微顿收敛，收笔根据弧长与提笔速度自然出锋
                half *= fountainTipFactor(cumLen[i], totalLen, stroke.width, exitFlickFactor)
            }

            if (i == 0 || i == pts.lastIndex) {
                val a = pts[max(i - 1, 0)]
                val b = pts[min(i + 1, pts.lastIndex)]
                val (tx, ty) = unitVec(b.x - a.x, b.y - a.y)
                left += Pt(pts[i].x - ty * half, pts[i].y + tx * half)
                right += Pt(pts[i].x + ty * half, pts[i].y - tx * half)
                continue
            }

            val prev = pts[i - 1]
            val cur = pts[i]
            val next = pts[i + 1]
            val (inX, inY) = unitVec(cur.x - prev.x, cur.y - prev.y)
            val (outX, outY) = unitVec(next.x - cur.x, next.y - cur.y)
            val dot = inX * outX + inY * outY

            if (dot >= 0.38f) {
                // 平缓曲线或直线：使用平滑均值切线
                val (tx, ty) = unitVec(inX + outX, inY + outY)
                left += Pt(cur.x - ty * half, cur.y + tx * half)
                right += Pt(cur.x + ty * half, cur.y - tx * half)
            } else {
                // 汉字急折角（折、钩、回锋，夹角 > ~68°）：
                // 外侧插入双法线圆润扇形过渡，内侧采用受限均值法线防止反向穿插扭成蝴蝶结
                val cross = inX * outY - inY * outX
                val nInLx = -inY; val nInLy = inX
                val nOutLx = -outY; val nOutLy = outX
                val (midLx, midLy) = unitVec(nInLx + nOutLx, nInLy + nOutLy)

                if (cross >= 0f) {
                    // 向右/顺时针转折：left 为内侧，right 为外侧凸角
                    left += Pt(cur.x + midLx * half * 0.85f, cur.y + midLy * half * 0.85f)
                    right += Pt(cur.x - nInLx * half, cur.y - nInLy * half)
                    right += Pt(cur.x - midLx * half, cur.y - midLy * half)
                    right += Pt(cur.x - nOutLx * half, cur.y - nOutLy * half)
                } else {
                    // 向左/逆时针转折：left 为外侧凸角，right 为内侧
                    left += Pt(cur.x + nInLx * half, cur.y + nInLy * half)
                    left += Pt(cur.x + midLx * half, cur.y + midLy * half)
                    left += Pt(cur.x + nOutLx * half, cur.y + nOutLy * half)
                    right += Pt(cur.x - midLx * half * 0.85f, cur.y - midLy * half * 0.85f)
                }
            }
        }
        return left + right.asReversed()
    }

    private fun unitVec(dx: Float, dy: Float): Pair<Float, Float> {
        val len = hypot(dx, dy)
        return if (len < 1e-4f) 1f to 0f else (dx / len) to (dy / len)
    }

    /** 根据末端采样点速度估算收笔挥出强度（0..1），快速撇捺时出锋更明显。 */
    private fun computeExitFlick(pts: List<InkPoint>): Float {
        if (pts.size < 4) return 0f
        val a = pts[pts.size - 3]
        val b = pts.last()
        val dt = (b.t - a.t).coerceAtLeast(1L).toFloat()
        val dist = hypot(b.x - a.x, b.y - a.y)
        if (b.t <= 0L || a.t <= 0L) return 0.35f
        val v = dist / dt // px/ms
        return ((v - 0.35f) / 1.4f).coerceIn(0.15f, 1f)
    }

    private fun arcTaperFactor(s: Float, total: Float, taperZone: Float, minRatio: Float): Float {
        val zone = min(taperZone, total * 0.35f)
        if (zone <= 1f) return 1f
        val distFromEnd = min(s, total - s)
        if (distFromEnd >= zone) return 1f
        return minRatio + (1f - minRatio) * (distFromEnd / zone)
    }

    private fun fountainTipFactor(s: Float, total: Float, baseWidth: Float, flick: Float): Float {
        // 起笔微敛（约 1.5 倍笔宽内从 0.68 过渡到 1.0）
        val startZone = min(baseWidth * 1.6f, total * 0.2f)
        if (startZone > 0.5f && s < startZone) {
            return 0.68f + 0.32f * (s / startZone)
        }
        // 收笔出锋：快速挥出时收尖至 0.28 倍，慢速停笔保持饱满圆润（0.75 倍）
        val endZone = min(baseWidth * (2.2f + 2.8f * flick), total * 0.32f)
        val remain = total - s
        if (endZone > 0.5f && remain < endZone) {
            val endMin = 0.72f - 0.44f * flick
            return endMin + (1f - endMin) * (remain / endZone)
        }
        return 1f
    }

    /** 等宽笔的中心折线（已去重）。 */
    fun centerline(stroke: Stroke): List<Pt> = dedupe(stroke.points).map { Pt(it.x, it.y) }

    /** 单点笔画（点按）的圆点半径。 */
    fun dotRadius(stroke: Stroke): Float {
        val p = stroke.points.firstOrNull() ?: return stroke.width / 2f
        return widthAt(stroke, p.pressure) / 2f
    }

    /** 铅笔侧锋：笔身越倾斜线条越宽，完全放平时最多 2.5 倍。其他笔型不受倾角影响。 */
    internal fun tiltFactor(pen: PenType, tilt: Float): Float {
        if (pen != PenType.PENCIL || tilt <= 0f) return 1f
        return 1f + 1.5f * (tilt / (Math.PI.toFloat() / 2f)).coerceIn(0f, 1f)
    }

    /** 毛笔两端收细：端点处 0.25 倍，逐渐过渡到 1 倍。 */
    internal fun taperFactor(index: Int, count: Int): Float {
        val span = min(TAPER_POINTS, count / 3)
        if (span <= 0) return 1f
        val d = min(index, count - 1 - index)
        if (d >= span) return 1f
        return 0.25f + 0.75f * (d.toFloat() / span)
    }

    /** 笔画的包围盒 [minX, minY, maxX, maxY]，已包含笔宽。 */
    fun bounds(stroke: Stroke): FloatArray {
        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
        for (p in stroke.points) {
            minX = min(minX, p.x); minY = min(minY, p.y)
            maxX = max(maxX, p.x); maxY = max(maxY, p.y)
        }
        val pad = stroke.width
        return floatArrayOf(minX - pad, minY - pad, maxX + pad, maxY + pad)
    }

    /** 多条笔画的联合包围盒；列表为空时返回 null。 */
    fun bounds(strokes: Collection<Stroke>): FloatArray? {
        if (strokes.isEmpty()) return null
        val out = floatArrayOf(Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
        for (s in strokes) {
            val b = bounds(s)
            out[0] = min(out[0], b[0]); out[1] = min(out[1], b[1])
            out[2] = max(out[2], b[2]); out[3] = max(out[3], b[3])
        }
        return out
    }

    /** 去掉连续重复点，避免法线方向计算出 NaN。 */
    private fun dedupe(points: List<InkPoint>): List<InkPoint> {
        if (points.size < 2) return points
        val out = ArrayList<InkPoint>(points.size)
        out += points[0]
        for (i in 1 until points.size) {
            val p = points[i]; val q = out.last()
            if (p.x != q.x || p.y != q.y) out += p
        }
        return out
    }
}
