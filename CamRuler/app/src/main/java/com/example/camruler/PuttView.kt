package com.example.camruler

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

/**
 * 경사 다이얼과 퍼팅 라인 그림.
 *
 * 두 단계가 보여 줄 것이 결국 같은 평면 위의 이야기라 한 뷰에서 모드만 바꿔 그린다.
 *  - SLOPE: 폰을 그린에 내려놓은 동안 그 자리의 경사를 실시간으로 (내리막 화살표 + 숫자)
 *  - LINE : 공에서 홀까지 위에서 내려다본 그림 (직선, 실제 궤적, 조준점)
 */
class PuttView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class Mode { SLOPE, LINE }

    private val dp = resources.displayMetrics.density

    var mode = Mode.SLOPE
        set(v) {
            field = v; invalidate()
        }

    /** SLOPE 모드에서 그릴 값 */
    private var alongGrade = 0.0
    private var crossGrade = 0.0
    private var slopeSteady = false
    private var slopeFlat = false

    /** 다이얼 아래에 붙는 단계 안내(정밀 측정 1/2, 2/2) */
    var note: String? = null
        set(v) {
            if (field != v) {
                field = v; invalidate()
            }
        }

    /** LINE 모드에서 그릴 값 */
    private var advice: Putt.Advice? = null

    fun showSlope(along: Double, cross: Double, steady: Boolean, laidFlat: Boolean) {
        if (along == alongGrade && cross == crossGrade &&
            steady == slopeSteady && laidFlat == slopeFlat
        ) return
        alongGrade = along
        crossGrade = cross
        slopeSteady = steady
        slopeFlat = laidFlat
        invalidate()
    }

    fun showLine(a: Putt.Advice?) {
        advice = a
        invalidate()
    }

    // ── 페인트 ──

    private val greenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(24, 74, 44) }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * dp
        color = Color.argb(70, 255, 255, 255)
    }
    private val straightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * dp
        color = Color.argb(130, 255, 255, 255)
        pathEffect = DashPathEffect(floatArrayOf(7 * dp, 6 * dp), 0f)
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f * dp
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.rgb(255, 235, 130)
    }
    private val aimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * dp
        strokeCap = Paint.Cap.ROUND
        color = Color.rgb(120, 220, 255)
    }
    private val ballPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val holePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(20, 20, 20) }
    private val holeRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * dp
        color = Color.WHITE
    }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 150, 120) }
    private val dialPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * dp
        color = Color.argb(150, 255, 255, 255)
    }
    private val bigText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 30f * dp
        textAlign = Paint.Align.CENTER
    }
    private val midText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 15f * dp
        textAlign = Paint.Align.CENTER
    }
    private val smallText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(210, 255, 255, 255)
        textSize = 12f * dp
        textAlign = Paint.Align.CENTER
    }

    private val path = Path()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0 || h <= 0) return
        canvas.drawColor(Color.argb(235, 12, 34, 22))
        when (mode) {
            Mode.SLOPE -> drawSlope(canvas, w, h)
            Mode.LINE -> drawLine(canvas, w, h)
        }
    }

    // ── 경사 다이얼 ──

    private fun drawSlope(canvas: Canvas, w: Float, h: Float) {
        val cx = w / 2
        val cy = h * 0.42f
        val r = minOf(w, h * 0.8f) * 0.30f

        // 눈금 원(1%, 2%, 3%)
        for (k in 1..3) {
            canvas.drawCircle(cx, cy, r * k / 3f, gridPaint)
        }
        canvas.drawCircle(cx, cy, r, dialPaint)
        canvas.drawLine(cx, cy - r, cx, cy - r - 10 * dp, dialPaint)
        smallText.textAlign = Paint.Align.CENTER
        canvas.drawText("홀 방향", cx, cy - r - 16 * dp, smallText)

        if (!slopeFlat) {
            canvas.drawText("폰을 그린 위에 화면이 위로 오게 내려놓으세요", cx, cy + r + 30 * dp, midText)
            return
        }

        // 내리막 방향 화살표. 길이는 경사 크기(3% 를 반지름으로 본다)
        val total = hypot(alongGrade, crossGrade)
        val ang = atan2(-crossGrade, -alongGrade)          // 12시 = 홀 방향
        val len = (total / 0.03 * r).coerceAtMost(r * 1.25).toFloat()
        if (len > 3 * dp) {
            // 화면에서 12시가 위쪽, 3시가 오른쪽
            val ex = cx + (sin(ang) * len).toFloat()
            val ey = cy - (cos(ang) * len).toFloat()
            arrowPaint.strokeWidth = 4f * dp
            arrowPaint.style = Paint.Style.STROKE
            canvas.drawLine(cx, cy, ex, ey, arrowPaint)
            arrowPaint.style = Paint.Style.FILL
            path.reset()
            val head = 9 * dp
            val ux = (ex - cx) / len
            val uy = (ey - cy) / len
            path.moveTo(ex + ux * head, ey + uy * head)
            path.lineTo(ex - uy * head * 0.6f, ey + ux * head * 0.6f)
            path.lineTo(ex + uy * head * 0.6f, ey - ux * head * 0.6f)
            path.close()
            canvas.drawPath(path, arrowPaint)
        }
        canvas.drawCircle(cx, cy, 3f * dp, ballPaint)

        val clock = Putt.fallLineClock(alongGrade, crossGrade).let { if (it == 0) 12 else it }
        bigText.color = if (slopeSteady) Color.WHITE else Color.rgb(255, 190, 80)
        canvas.drawText("%.1f%%".format(total * 100), cx, cy + r + 44 * dp, bigText)
        canvas.drawText("내리막 %d시 방향".format(clock), cx, cy + r + 68 * dp, midText)
        canvas.drawText(
            "%s %.1f%%   ·   %s %.1f%%".format(
                if (alongGrade >= 0) "오르막" else "내리막", abs(alongGrade) * 100,
                if (crossGrade >= 0) "오른쪽 높음" else "왼쪽 높음", abs(crossGrade) * 100
            ), cx, cy + r + 92 * dp, midText
        )
        canvas.drawText(
            if (slopeSteady) "안정 — 측정을 누르세요" else "값이 안정될 때까지 기다리세요",
            cx, cy + r + 114 * dp, smallText
        )
        note?.let { canvas.drawText(it, cx, cy + r + 136 * dp, midText) }
    }

    // ── 퍼팅 라인 ──

    private fun drawLine(canvas: Canvas, w: Float, h: Float) {
        val a = advice
        if (a == null) {
            canvas.drawText("경사와 거리를 먼저 재세요", w / 2, h / 2, midText)
            return
        }

        // 공(0,0) · 홀(L,0) · 궤적 · 조준점이 모두 들어오도록 배율을 잡는다
        var minY = -0.2
        var maxY = 0.2
        var i = 0
        while (i < a.path.size) {
            val y = a.path[i + 1].toDouble()
            if (y < minY) minY = y
            if (y > maxY) maxY = y
            i += 2
        }
        if (a.aimOffsetM < minY) minY = a.aimOffsetM
        if (a.aimOffsetM > maxY) maxY = a.aimOffsetM
        val padM = max((maxY - minY) * 0.15, 0.2)
        minY -= padM
        maxY += padM

        val marginPx = 26 * dp
        val usableW = w - marginPx * 2
        val usableH = h - marginPx * 2 - 34 * dp
        val spanX = a.lengthM * 1.12
        val spanY = maxY - minY
        val scale = minOf(usableW / spanY, usableH / spanX).toFloat()

        val originX = marginPx + (usableW - (spanY * scale).toFloat()) / 2 -
                (minY * scale).toFloat()
        val originY = h - marginPx - 34 * dp - (a.lengthM * 0.06 * scale).toFloat()

        fun sx(y: Double) = originX + (y * scale).toFloat()
        fun sy(x: Double) = originY - (x * scale).toFloat()

        // 그린 바닥
        canvas.drawRect(0f, 0f, w, h - 30 * dp, greenPaint)

        // 잰 지점마다 그 자리의 내리막 방향을 표시한다. 구간마다 경사가 다르면 눈에 보인다.
        val marks = if (a.profile.count > 1) doubleArrayOf(0.0, 0.5, 1.0) else doubleArrayOf(0.5)
        for (t in marks) {
            drawFallArrow(
                canvas, sx(0.0) - 30 * dp, sy(a.lengthM * t), 13 * dp,
                a.profile.alongAt(t), a.profile.crossAt(t)
            )
        }

        // 공 → 홀 직선
        canvas.drawLine(sx(0.0), sy(0.0), sx(0.0), sy(a.lengthM), straightPaint)

        // 조준선(공에서 조준점까지)
        canvas.drawLine(sx(0.0), sy(0.0), sx(a.aimOffsetM), sy(a.lengthM), aimPaint)
        val ax = sx(a.aimOffsetM)
        val ay = sy(a.lengthM)
        canvas.drawLine(ax - 7 * dp, ay - 7 * dp, ax + 7 * dp, ay + 7 * dp, aimPaint)
        canvas.drawLine(ax - 7 * dp, ay + 7 * dp, ax + 7 * dp, ay - 7 * dp, aimPaint)

        // 실제 궤적
        path.reset()
        path.moveTo(sx(a.path[1].toDouble()), sy(a.path[0].toDouble()))
        i = 2
        while (i < a.path.size) {
            path.lineTo(sx(a.path[i + 1].toDouble()), sy(a.path[i].toDouble()))
            i += 2
        }
        canvas.drawPath(path, trackPaint)

        // 홀과 공
        canvas.drawCircle(sx(0.0), sy(a.lengthM), 8f * dp, holePaint)
        canvas.drawCircle(sx(0.0), sy(a.lengthM), 8f * dp, holeRing)
        canvas.drawCircle(sx(0.0), sy(0.0), 6f * dp, ballPaint)

        // 눈금: 조준 거리
        smallText.textAlign = Paint.Align.CENTER
        canvas.drawText(
            "조준 %s %.0fcm".format(if (a.aimRight) "오른쪽" else "왼쪽", abs(a.aimOffsetM) * 100),
            ax, ay - 14 * dp, smallText
        )
        canvas.drawText("%.1f m".format(a.lengthM), sx(0.0) - 26 * dp, sy(a.lengthM / 2), smallText)
    }

    /** 내리막이 어느 쪽인지 작은 화살표로 */
    private fun drawFallArrow(
        canvas: Canvas, cx: Float, cy: Float, r: Float, along: Double, cross: Double
    ) {
        canvas.drawCircle(cx, cy, r, gridPaint)
        val total = hypot(along, cross)
        if (total < 1e-4) return
        val ang = atan2(-cross, -along)
        val ex = cx + (sin(ang) * r).toFloat()
        val ey = cy - (cos(ang) * r).toFloat()
        arrowPaint.style = Paint.Style.STROKE
        arrowPaint.strokeWidth = 3f * dp
        canvas.drawLine(cx, cy, ex, ey, arrowPaint)
        smallText.textAlign = Paint.Align.RIGHT
        canvas.drawText("%.1f%%".format(total * 100), cx - r - 4 * dp, cy + 4 * dp, smallText)
        smallText.textAlign = Paint.Align.CENTER
    }
}
