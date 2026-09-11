package com.example.camruler

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.tan

/**
 * 카메라 프리뷰 위에 조준 정보를 그리는 오버레이.
 *
 * 그리는 것: 십자 조준점, 수평선(0°), 좌우 기울기 표시.
 *
 * 화면 좌표 변환은 PeakFinder 와 같은 방식이다. 방향 벡터를 카메라 좌표계로 옮긴 뒤
 * 초점거리(px)를 곱해 나눈다. 초점거리는 프리뷰가 FILL_CENTER 로 확대된 상태를 기준으로 잡는다.
 */
class MeasureOverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private val dp = resources.displayMetrics.density

    private var tracker: OrientationTracker? = null

    private var imgW = 3.0
    private var imgH = 4.0
    private var hfovDeg = 66.0
    private var fovAdjustDeg = 0

    /** 카메라 광축과 기기 몸체의 어긋남 보정(도) */
    var tiltOffsetDeg = 0.0

    /**
     * 조준 확대 배율. 화면이 담는 화각이 그만큼 좁아지므로 초점거리(px)에 그대로 곱한다.
     * 조준선은 화면 정중앙 = 광축이라 배율과 무관하고, 측정값도 영향을 받지 않는다.
     */
    var zoomRatio = 1.0
        set(v) {
            if (field != v) {
                field = v
                markDirty()
            }
        }

    /** 조준점 아래에 띄우는 실시간 값 */
    var reticleText: String = ""
        set(v) {
            if (field != v) {
                field = v
                markDirty()
            }
        }

    /** 지금 폰이 충분히 안정적인지(조준점 색으로 알린다) */
    var steady = true
        set(v) {
            if (field != v) {
                field = v
                markDirty()
            }
        }


    /** 대기 모드 안내. null 이 아니면 이 문구만 띄우고 나머지는 그리지 않는다. */
    var idleText: String? = null
        set(v) {
            if (field != v) {
                field = v
                markDirty()
            }
        }

    /**
     * 지금 카메라로 조준하는 단계인가. 아니면(경사·라인 단계) 조준점을 그리지 않는다.
     * 이 뷰는 대기 안내를 덮어 그려야 해서 화면 맨 위에 깔려 있다.
     */
    var aiming = true
        set(v) {
            if (field != v) {
                field = v
                markDirty()
            }
        }

    fun setTracker(t: OrientationTracker) {
        tracker = t
    }

    /**
     * @param imageW/[imageH] 프리뷰 영상 크기(화면 방향 기준)
     * @param horizontalFovDeg 그 영상의 가로 화각
     */
    fun setPreviewGeometry(imageW: Int, imageH: Int, horizontalFovDeg: Double) {
        if (imageW <= 0 || imageH <= 0) return
        imgW = imageW.toDouble()
        imgH = imageH.toDouble()
        hfovDeg = horizontalFovDeg
        markDirty()
    }

    fun setFovAdjust(deg: Int) {
        if (fovAdjustDeg == deg) return
        fovAdjustDeg = deg
        markDirty()
    }

    /**
     * 자세가 갱신될 때마다 호출된다.
     *
     * 폰을 가만히 들고 있어도 센서는 계속 값을 보내온다. 그때마다 다시 그리면
     * 화면에 달라지는 것 없이 GPU 와 메인 스레드만 깨우는 셈이라,
     * 자세가 눈에 띄게 움직였거나 표시할 내용이 바뀐 경우에만 다시 그린다(최대 30fps).
     */
    fun onOrientationChanged() {
        if (!dataDirty && !attitudeMoved()) return
        val now = SystemClock.uptimeMillis()
        if (now - lastDrawAt < MIN_FRAME_MS) return
        invalidate()
    }

    private fun markDirty() {
        dataDirty = true
        invalidate()
    }

    /** 마지막으로 그린 자세와 지금 자세가 의미 있게 다른가 */
    private fun attitudeMoved(): Boolean {
        val t = tracker ?: return false
        for (i in 0..8) {
            if (abs(t.matrix[i] - drawnMatrix[i]) > MOVE_EPS) return true
        }
        return false
    }

    private val drawnMatrix = FloatArray(9)
    private var dataDirty = true
    private var lastDrawAt = 0L

    // ── 페인트 ──

    private val reticlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * dp
        strokeCap = Paint.Cap.ROUND
        color = Color.WHITE
    }

    /** 조준선·수평선을 밝은 배경에서도 보이게 하는 검은 테두리 */
    private val reticleHalo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.argb(130, 0, 0, 0)
    }
    private val horizonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * dp
        color = Color.argb(150, 120, 220, 255)
    }
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(170, 0, 0, 0)
    }
    private val readoutPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 16f * dp
        textAlign = Paint.Align.CENTER
    }
    private val levelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * dp
        color = Color.argb(140, 255, 255, 255)
    }
    private val levelFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val msgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 15f * dp
        textAlign = Paint.Align.CENTER
    }

    private val vec = DoubleArray(3)
    private val box = RectF()

    // 화면 투영에 쓰는 값 (onDraw 에서 매번 갱신)
    private var fx = 1.0
    private var cx = 0.0
    private var cy = 0.0

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val t = tracker
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0 || h <= 0) return
        lastDrawAt = SystemClock.uptimeMillis()
        dataDirty = false

        idleText?.let {
            canvas.drawColor(Color.argb(140, 0, 0, 0))
            drawMessage(canvas, it)
            return
        }
        if (!aiming) return
        if (t == null || !t.hasData) {
            drawMessage(canvas, "자세 센서 준비 중…")
            return
        }
        System.arraycopy(t.matrix, 0, drawnMatrix, 0, 9)

        // FILL_CENTER 로 확대된 프리뷰 기준 초점거리(px). 픽셀은 정사각형으로 가정한다.
        val scale = maxOf(w / imgW, h / imgH)
        val dispW = imgW * scale
        val fov = Math.toRadians((hfovDeg + fovAdjustDeg).coerceIn(20.0, 140.0))
        fx = (dispW / 2.0) / tan(fov / 2.0) * zoomRatio
        cx = w / 2.0
        cy = h / 2.0

        drawHorizon(canvas, t, w)
        drawReticle(canvas)
        drawLevel(canvas, t, w)
    }

    // ── 좌표 변환 ──

    /**
     * 보정된 각도(사용자에게 보여주는 값)를 화면 좌표로 옮긴다.
     * 카메라 뒤쪽이면 false.
     */
    private fun project(azDeg: Double, elDegCorrected: Double, out: FloatArray): Boolean {
        val t = tracker ?: return false
        val az = Math.toRadians(azDeg)
        val el = Math.toRadians(elDegCorrected - tiltOffsetDeg)   // 센서 원본 각으로 되돌린다
        val c = cos(el)
        t.toCameraFrame(sin(az) * c, cos(az) * c, sin(el), vec)
        if (vec[1] <= 0.08) return false
        out[0] = (cx + fx * vec[0] / vec[1]).toFloat()
        out[1] = (cy - fx * vec[2] / vec[1]).toFloat()
        return true
    }

    private val pt = FloatArray(2)
    private val pt2 = FloatArray(2)

    // ── 요소별 그리기 ──

    /** 보정을 반영한 진짜 수평선(올려본각 0°) */
    private fun drawHorizon(canvas: Canvas, t: OrientationTracker, w: Float) {
        val az = t.azimuthDeg
        if (!project(az - 30.0, 0.0, pt) || !project(az + 30.0, 0.0, pt2)) return
        val dx = pt2[0] - pt[0]
        val dy = pt2[1] - pt[1]
        val len = hypot(dx, dy)
        if (len < 1f) return
        val ext = (w * 2f) / len                 // 화면을 덮을 만큼 양쪽으로 연장
        val x1 = pt[0] - dx * ext
        val y1 = pt[1] - dy * ext
        val x2 = pt2[0] + dx * ext
        val y2 = pt2[1] + dy * ext
        reticleHalo.strokeWidth = 3.5f * dp
        canvas.drawLine(x1, y1, x2, y2, reticleHalo)
        canvas.drawLine(x1, y1, x2, y2, horizonPaint)
    }


    /**
     * 조준점.
     *
     * 밝은 하늘과 어두운 아스팔트 어디에 올려도 보여야 하므로, 같은 모양을 검은 테두리로
     * 한 번 더 그린 뒤(halo) 그 위에 얹는다. 흰 선만 그리면 밝은 바닥에서 사라진다.
     */
    private fun drawReticle(canvas: Canvas) {
        val x = cx.toFloat()
        val y = cy.toFloat()
        val r = 14f * dp
        reticleHalo.strokeWidth = 5f * dp
        drawReticleShape(canvas, x, y, r, reticleHalo)
        reticlePaint.color = if (steady) Color.WHITE else Color.rgb(255, 190, 80)
        drawReticleShape(canvas, x, y, r, reticlePaint)

        if (reticleText.isNotEmpty()) {
            val tw = readoutPaint.measureText(reticleText)
            box.set(
                x - tw / 2 - 7 * dp, y + r * 2.2f,
                x + tw / 2 + 7 * dp, y + r * 2.2f + readoutPaint.textSize + 10 * dp
            )
            canvas.drawRoundRect(box, 5 * dp, 5 * dp, boxPaint)
            canvas.drawText(reticleText, x, box.bottom - 7 * dp, readoutPaint)
        }
    }

    /** 조준점 모양(원 + 사방 눈금 + 가운데 점) */
    private fun drawReticleShape(canvas: Canvas, x: Float, y: Float, r: Float, p: Paint) {
        canvas.drawCircle(x, y, r, p)
        canvas.drawLine(x - r * 2.2f, y, x - r * 0.5f, y, p)
        canvas.drawLine(x + r * 0.5f, y, x + r * 2.2f, y, p)
        canvas.drawLine(x, y - r * 2.2f, x, y - r * 0.5f, p)
        canvas.drawLine(x, y + r * 0.5f, x, y + r * 2.2f, p)
        canvas.drawPoint(x, y, p)
    }

    /** 화면 위쪽의 좌우 수평 기포계 */
    private fun drawLevel(canvas: Canvas, t: OrientationTracker, w: Float) {
        val roll = t.rollDeg
        val trackW = 110f * dp
        val y = 18f * dp
        val left = w / 2 - trackW / 2
        canvas.drawLine(left, y, left + trackW, y, levelPaint)
        canvas.drawLine(w / 2, y - 5 * dp, w / 2, y + 5 * dp, levelPaint)
        val level = abs(roll) < 2.0
        levelFill.color = if (level) Color.rgb(120, 255, 160) else Color.rgb(255, 200, 90)
        val bx = (w / 2 + (roll.coerceIn(-20.0, 20.0) / 20.0 * trackW / 2)).toFloat()
        canvas.drawCircle(bx, y, 5f * dp, levelFill)
    }

    private fun drawMessage(canvas: Canvas, text: String) {
        val x = width / 2f
        val y = height / 2f
        val tw = msgPaint.measureText(text)
        box.set(x - tw / 2 - 10 * dp, y - 16 * dp, x + tw / 2 + 10 * dp, y + 10 * dp)
        canvas.drawRoundRect(box, 6 * dp, 6 * dp, boxPaint)
        canvas.drawText(text, x, y + 3 * dp, msgPaint)
    }

    private companion object {
        /** 재그리기 상한. 자세 표본이 33ms 마다 오므로 그보다 조금 짧게 잡는다. */
        const val MIN_FRAME_MS = 25L

        /** 이만큼도 안 움직였으면 다시 그리지 않는다(방향 코사인 기준, 약 0.06°) */
        const val MOVE_EPS = 0.001f
    }
}
