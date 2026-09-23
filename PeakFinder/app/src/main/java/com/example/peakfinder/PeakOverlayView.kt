package com.example.peakfinder

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan

/**
 * 카메라 프리뷰 위에 산봉우리 이름을 그리는 오버레이.
 *
 * 자세 행렬(화면 오른쪽 / 카메라 정면 / 화면 위)로 봉우리 방향 벡터를 변환한 뒤
 * 핀홀 카메라 투영으로 화면 좌표를 구하므로, 기기를 기울이거나 회전해도 위치가 맞는다.
 *
 * 전력 최적화
 * - 주기적 재그리기 타이머가 없다. 센서가 자세를 갱신할 때 [onOrientationChanged] 가 불리고,
 *   그때 "충분히 움직였는지 + 최소 프레임 간격을 넘겼는지"를 보고서야 invalidate 한다.
 *   기기를 가만히 두면 화면을 다시 그리지 않는다.
 * - 방향 벡터/라벨 문자열/글자 너비는 위치·목록이 바뀔 때만 미리 계산해 두고,
 *   매 프레임에는 곱셈 몇 번과 그리기만 한다(프레임 중 객체 할당 없음).
 */
class PeakOverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    /** 라벨 터치 콜백 */
    var onPeakClick: ((Peak) -> Unit)? = null

    /** 사용자가 화면을 끌어 방향 보정을 바꿨을 때 (방위 보정°, 상하 보정°) */
    var onCalibrationChanged: ((Double, Double) -> Unit)? = null

    /**
     * 사용자 방향 보정.
     *
     * 지자기 오차는 기기·장소마다 다르고 자동으로는 완전히 잡히지 않는다.
     * 그래서 화면을 좌우로 끌어 라벨을 실제 봉우리에 맞추면 그 값을 그대로 쓴다.
     * (좌우 = 방위, 상하 = 앙각)
     */
    var headingOffsetDeg = 0.0
        private set
    var pitchOffsetDeg = 0.0
        private set

    /**
     * 기준점 맞추기 모드.
     *
     * 방위를 눈대중이 아니라 정확히 맞추기 위한 것. 방위를 이미 아는 대상
     * (내가 아는 봉우리, 또는 계산된 태양 위치)이 **실제로 보이는 지점**을 누르면,
     * 그 화면 좌표를 방향 벡터로 되돌려 보정값을 계산한다.
     */
    var onAlignTap: ((bearingMagDeg: Double, elevationDeg: Double) -> Unit)? = null

    private var alignPrompt: String? = null

    fun startAlign(prompt: String) {
        alignPrompt = prompt
        requestRedraw()
    }

    fun cancelAlign() {
        alignPrompt = null
        requestRedraw()
    }

    val aligning: Boolean
        get() = alignPrompt != null

    /**
     * 화면 좌표 → 방향(자북 기준 방위각, 앙각).
     * 투영식을 그대로 뒤집는다. 보정값이 적용되기 전의 "센서가 보는" 방향이다.
     */
    private fun directionAt(x: Float, y: Float): DoubleArray? {
        val t = tracker ?: return null
        if (!t.hasData || width == 0 || height == 0) return null
        val a = (x - width / 2.0) / lastFx          // 화면 오른쪽 성분
        val c = -(y - height / 2.0) / lastFx        // 화면 위쪽 성분
        val m = t.matrix
        // world = M · (오른쪽, 정면, 위)
        val east = m[0] * a + m[1] * 1.0 + m[2] * c
        val north = m[3] * a + m[4] * 1.0 + m[5] * c
        val up = m[6] * a + m[7] * 1.0 + m[8] * c
        val len = kotlin.math.sqrt(east * east + north * north + up * up)
        if (len < 1e-9) return null
        val bearing = (Math.toDegrees(kotlin.math.atan2(east, north)) + 360.0) % 360.0
        val elev = Math.toDegrees(kotlin.math.asin(up / len))
        return doubleArrayOf(bearing, elev)
    }

    fun setCalibration(headingDeg: Double, pitchDeg: Double) {
        headingOffsetDeg = headingDeg.coerceIn(-MAX_HEADING_OFFSET, MAX_HEADING_OFFSET)
        pitchOffsetDeg = pitchDeg.coerceIn(-MAX_PITCH_OFFSET, MAX_PITCH_OFFSET)
        rebuildCache()
        requestRedraw()
    }

    private val dp = resources.displayMetrics.density

    private var tracker: OrientationTracker? = null
    private var peaks: List<Peak> = emptyList()

    private var hasFix = false
    private var obsAlt = 0.0
    private var declination = 0.0      // 자북 → 진북 편차(도)

    // 프리뷰 이미지 크기(화면 방향 기준)와 수평 화각
    private var imgW = 3.0
    private var imgH = 4.0
    private var hfovDeg = 66.0
    private var fovAdjustDeg = 0

    private var maxLabels = 40
    private var message: String? = null

    /** 가려진 봉우리를 아예 그리지 않을지 (false 면 흐리게 표시) */
    private var hideOccluded = false

    /** 이보다 낮은 봉우리는 그리지 않는다 (기본 150m) */
    private var minElevationM = 150.0

    /** 카메라 줌 배율 (1 = 기본) */
    private var zoomRatio = 1f

    private var running = false
    private var dataDirty = true
    private var lastDrawAt = 0L
    private var minFrameMs = 33L
    private val drawnMatrix = FloatArray(9)

    // ── 외부 설정 ──

    fun setTracker(t: OrientationTracker) {
        tracker = t
    }

    fun setPeaks(list: List<Peak>) {
        peaks = list
        rebuildCache()
        requestRedraw()
    }

    fun setObserver(altitude: Double, declinationDeg: Double) {
        obsAlt = altitude
        declination = declinationDeg
        hasFix = true
        rebuildCache()
        requestRedraw()
    }

    /** 현재 위치가 바뀌어 거리/방위가 갱신됐을 때 (문자열·방향 벡터 재계산) */
    fun onDistancesChanged() {
        rebuildCache()
        requestRedraw()
    }

    /** imageW/imageH 는 프리뷰 이미지 크기(화면 방향 기준 px) */
    fun setPreviewGeometry(imageW: Int, imageH: Int, horizontalFovDeg: Double) {
        if (imageW > 0 && imageH > 0) {
            imgW = imageW.toDouble()
            imgH = imageH.toDouble()
        }
        hfovDeg = horizontalFovDeg
        requestRedraw()
    }

    fun setFovAdjust(deg: Int) {
        fovAdjustDeg = deg
        requestRedraw()
    }

    fun setMaxLabels(n: Int) {
        maxLabels = n.coerceIn(5, 120)
        ensureSlots(maxLabels)
    }

    /** 절전 모드에서는 최대 프레임 수를 낮춘다 */
    fun setPowerSaving(on: Boolean) {
        minFrameMs = if (on) 66L else 33L
    }

    fun setHideOccluded(on: Boolean) {
        hideOccluded = on
        requestRedraw()
    }

    /** 이보다 낮은 봉우리는 그리지 않는다 */
    fun setMinElevation(meters: Int) {
        minElevationM = meters.toDouble()
        rebuildCache()
        requestRedraw()
    }

    /**
     * 카메라 줌 배율.
     *
     * 줌은 화각을 그 비율만큼 좁히는 것과 같으므로 초점거리(px)에 그대로 곱하면
     * 라벨이 확대된 영상과 계속 맞는다.
     */
    fun setZoomRatio(ratio: Float) {
        zoomRatio = ratio.coerceAtLeast(1f)
        requestRedraw()
    }

    fun setMessage(msg: String?) {
        message = msg
        requestRedraw()
    }

    fun resume() {
        running = true
        requestRedraw()
    }

    fun pause() {
        running = false
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        pause()
    }

    /** 데이터가 바뀌었을 때의 강제 갱신 */
    private fun requestRedraw() {
        dataDirty = true
        invalidate()
    }

    /**
     * 센서 갱신 콜백. 실제로 눈에 띄게 움직였을 때만 다시 그린다.
     * (기기를 가만히 두면 여기서 전부 걸러져 GPU/CPU 를 쓰지 않는다)
     */
    fun onOrientationChanged() {
        if (!running) return
        val t = tracker ?: return
        if (!t.hasData) return
        if (dataDirty) {
            invalidate()
            return
        }
        val now = SystemClock.uptimeMillis()
        if (now - lastDrawAt < minFrameMs) return
        var delta = 0f
        for (i in 0..8) delta += abs(t.matrix[i] - drawnMatrix[i])
        if (delta < MOVE_EPS) return
        invalidate()
    }

    // ── 미리 계산해 두는 값 ──

    /** 봉우리별 방향 단위벡터 (자북 기준 동/북/상), 3개씩 */
    private var dirs = DoubleArray(0)
    private var labelName = arrayOfNulls<String>(0)
    private var labelDist = arrayOfNulls<String>(0)
    private var labelW = FloatArray(0)

    /** 앞 능선에 가려진 봉우리 (흐리게 그리거나 건너뛴다) */
    private var labelOccluded = BooleanArray(0)

    /** 최소 높이에 못 미쳐 감추는 봉우리 */
    private var labelTooLow = BooleanArray(0)

    /** 봉우리 앙각(rad) — 화면에서 얼마나 크게 보이는지 */
    private var labelAngle = FloatArray(0)

    /**
     * 라벨을 그릴 순서.
     *
     * 가까운 순으로 그리면 주변의 낮은 봉우리들이 자리를 다 차지해
     * 멀리 있는 큰 산이 밀려나 사라진다. 그래서 **앙각이 큰(= 화면에서 크게 보이는)**
     * 봉우리부터 자리를 잡는다.
     */
    private var drawOrder = IntArray(0)

    /** 방위 눈금 8개의 방향 벡터 (자북 기준 동/북) */
    private val compassDir = DoubleArray(16).also { arr ->
        // GPS fix 전(편각 0)에도 방위 눈금은 보이도록 미리 채워 둔다
        for (i in 0 until 8) {
            val br = Math.toRadians(i * 45.0)
            arr[i * 2] = sin(br)
            arr[i * 2 + 1] = cos(br)
        }
    }

    private fun rebuildCache() {
        val n = peaks.size
        if (dirs.size < n * 3) {
            dirs = DoubleArray(n * 3)
            labelName = arrayOfNulls(n)
            labelDist = arrayOfNulls(n)
            labelW = FloatArray(n)
            labelOccluded = BooleanArray(n)
            labelTooLow = BooleanArray(n)
            labelAngle = FloatArray(n)
        }
        for (i in 0 until n) {
            val p = peaks[i]
            val ele = p.elevationM
            // 고도를 알면 실제 앙각(지구 곡률·대기 굴절 보정)으로, 모르면 수평선에 그린다
            val elev = (if (ele != null) Geo.elevationAngle(p.distanceM, obsAlt, ele) else 0.0) +
                    Math.toRadians(pitchOffsetDeg)
            val br = Math.toRadians(p.bearingDeg - declination + headingOffsetDeg)
            val ce = cos(elev)
            dirs[i * 3] = sin(br) * ce
            dirs[i * 3 + 1] = cos(br) * ce
            dirs[i * 3 + 2] = sin(elev)
            labelAngle[i] = elev.toFloat()

            val sub = StringBuilder()
            if (ele != null) sub.append(ele.toInt()).append("m · ")
            sub.append(Geo.formatDistance(p.distanceM))
            if (p.visible == false) sub.append(" · 가림")
            if (p.source == "naver") sub.append(" · N")
            val dist = sub.toString()
            labelName[i] = p.name
            labelDist[i] = dist
            labelOccluded[i] = p.visible == false
            labelTooLow[i] = ele != null && ele < minElevationM
            labelW[i] = maxOf(namePaint.measureText(p.name), distPaint.measureText(dist))
        }
        for (i in 0 until 8) {
            val br = Math.toRadians(i * 45.0 - declination + headingOffsetDeg)
            compassDir[i * 2] = sin(br)
            compassDir[i * 2 + 1] = cos(br)
        }

        // 앙각이 큰(크게 보이는) 봉우리부터 자리를 잡도록 순서를 만든다.
        // 높이를 아직 모르면 앙각이 0이라 원래 순서(가까운 순)가 유지된다.
        val order = (0 until n).sortedByDescending { labelAngle[it] }
        drawOrder = IntArray(n) { order[it] }
    }

    // ── 그리기 ──

    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val markerShadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(160, 0, 0, 0)
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 255, 255, 255)
        strokeWidth = 1.5f * dp
    }
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(175, 0, 0, 0) }
    private val boxEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(200, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1f * dp
    }
    private val namePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 15 * dp
        isFakeBoldText = true
    }
    private val distPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(230, 255, 220, 120)
        textSize = 12 * dp
    }
    private val horizonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(90, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1f * dp
    }
    private val compassPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(220, 255, 255, 255)
        textSize = 13 * dp
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val msgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 14 * dp
        textAlign = Paint.Align.CENTER
    }
    private val msgBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(150, 0, 0, 0) }
    private val zoomPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(230, 255, 255, 255)
        textSize = 15 * dp
        textAlign = Paint.Align.RIGHT
        isFakeBoldText = true
        setShadowLayer(3f, 0f, 1f, Color.argb(180, 0, 0, 0))
    }

    private val vec = DoubleArray(3)
    private val vec2 = DoubleArray(3)
    private val path = Path()
    private val tmpRect = RectF()

    // 배치된 라벨 (매 프레임 재사용 — 프레임 중 할당 없음)
    private var slotRect = Array(0) { RectF() }
    private var slotPeak = arrayOfNulls<Peak>(0)
    private var slotAnchorX = FloatArray(0)
    private var slotAnchorY = FloatArray(0)
    private var slotCount = 0

    private fun ensureSlots(n: Int) {
        if (slotRect.size >= n) return
        slotRect = Array(n) { if (it < slotRect.size) slotRect[it] else RectF() }
        slotPeak = arrayOfNulls(n)
        slotAnchorX = FloatArray(n)
        slotAnchorY = FloatArray(n)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        slotCount = 0

        val t = tracker
        val w = width.toFloat()
        val h = height.toFloat()
        if (t == null || !t.hasData || w <= 0 || h <= 0) {
            drawMessage(canvas, message ?: "센서 준비 중…")
            return
        }

        System.arraycopy(t.matrix, 0, drawnMatrix, 0, 9)
        lastDrawAt = SystemClock.uptimeMillis()
        dataDirty = false

        // FILL_CENTER 로 확대된 프리뷰 기준 초점거리(px). 픽셀은 정사각형으로 가정한다.
        val scale = maxOf(w / imgW, h / imgH)
        val dispW = imgW * scale
        val fov = Math.toRadians((hfovDeg + fovAdjustDeg).coerceIn(20.0, 140.0))
        // 줌은 화각을 좁히는 것과 같다 → 초점거리에 배율을 곱한다
        val fx = (dispW / 2.0) / tan(fov / 2.0) * zoomRatio
        lastFx = fx
        val cx = w / 2.0
        val cy = h / 2.0

        drawHorizon(canvas, t, fx, cx, cy, w)
        drawCompass(canvas, t, fx, cx, w)
        if (zoomRatio > 1.05f) {
            canvas.drawText(
                String.format(Locale.KOREA, "%.1f×", zoomRatio), w - 10 * dp, 22 * dp, zoomPaint
            )
        }

        if (!hasFix) {
            drawMessage(canvas, message ?: "GPS 위치 확인 중…")
            return
        }
        if (peaks.isEmpty()) {
            drawMessage(canvas, message ?: "주변에서 찾은 봉우리가 없습니다")
            return
        }
        ensureSlots(maxLabels)

        val markerH = 9 * dp
        val gap = 18 * dp
        val padX = 7 * dp
        val padY = 5 * dp
        val boxH = namePaint.textSize + distPaint.textSize + 4 * dp + padY * 2
        val minTop = 34 * dp
        val marginX = 40 * dp

        for (oi in peaks.indices) {               // 크게 보이는 봉우리부터
            if (slotCount >= maxLabels) break
            val i = if (oi < drawOrder.size) drawOrder[oi] else oi
            if (labelTooLow[i]) continue         // 최소 높이 미만
            val dim = labelOccluded[i]
            if (dim && hideOccluded) continue    // 앞 능선에 가린 봉우리

            t.toCameraFrame(dirs[i * 3], dirs[i * 3 + 1], dirs[i * 3 + 2], vec)
            val fwd = vec[1]
            if (fwd <= 0.08) continue            // 카메라 뒤쪽
            val sx = (cx + fx * (vec[0] / fwd)).toFloat()
            if (sx < -marginX || sx > w + marginX) continue
            val sy = (cy - fx * (vec[2] / fwd)).toFloat()
            if (sy < -h || sy > h * 2) continue

            val boxW = labelW[i] + padX * 2

            // 위쪽으로 밀어가며 겹치지 않는 자리 찾기
            var top = sy - gap - boxH
            var ok = false
            var guard = 0
            while (guard++ < 24 && top >= minTop) {
                tmpRect.set(sx - boxW / 2, top, sx + boxW / 2, top + boxH)
                var clash = false
                for (s in 0 until slotCount) {
                    if (RectF.intersects(slotRect[s], tmpRect)) {
                        clash = true
                        break
                    }
                }
                if (!clash) {
                    ok = true
                    break
                }
                top -= boxH + 3 * dp
            }
            if (!ok) continue

            val r = slotRect[slotCount]
            r.set(tmpRect)
            slotPeak[slotCount] = peaks[i]
            slotAnchorX[slotCount] = sx
            slotAnchorY[slotCount] = sy
            slotCount++

            // 가려진 봉우리는 흐리게 (숨김 설정이 꺼져 있을 때만 여기까지 온다)
            markerPaint.alpha = if (dim) 115 else 255
            markerShadow.alpha = if (dim) 70 else 160
            linePaint.alpha = if (dim) 85 else 190
            boxPaint.alpha = if (dim) 85 else 175
            boxEdge.alpha = if (dim) 90 else 200
            namePaint.alpha = if (dim) 120 else 255
            distPaint.alpha = if (dim) 110 else 230

            // 봉우리 표시 — 아래 꼭짓점이 정상 좌표(sx, sy) 에 정확히 닿는 삼각형
            path.reset()
            path.moveTo(sx, sy)
            path.lineTo(sx - markerH * 0.7f, sy - markerH)
            path.lineTo(sx + markerH * 0.7f, sy - markerH)
            path.close()
            canvas.drawPath(path, markerShadow)
            canvas.drawPath(path, markerPaint)
            canvas.drawLine(sx, sy - markerH, sx, r.bottom, linePaint)

            canvas.drawRoundRect(r, 6 * dp, 6 * dp, boxPaint)
            canvas.drawRoundRect(r, 6 * dp, 6 * dp, boxEdge)
            canvas.drawText(labelName[i]!!, r.left + padX, r.top + padY + namePaint.textSize, namePaint)
            canvas.drawText(
                labelDist[i]!!, r.left + padX,
                r.top + padY + namePaint.textSize + 2 * dp + distPaint.textSize, distPaint
            )
        }

        val prompt = alignPrompt
        if (prompt != null) {
            drawMessage(canvas, prompt)
        } else if (dragging) {
            // 끌어서 맞추는 중에는 지금 보정값을 보여 준다 (실수로 끌었을 때도 바로 알 수 있게)
            drawMessage(
                canvas,
                String.format(
                    Locale.KOREA, "방향 보정  %+.1f°   상하 %+.1f°",
                    headingOffsetDeg, pitchOffsetDeg
                )
            )
        } else if (slotCount == 0) {
            drawMessage(canvas, "이 방향에는 표시할 봉우리가 없습니다")
        }
    }

    /**
     * 수평선(앙각 0도)은 핀홀 투영에서 항상 직선이므로 두 점만 계산해 잇는다.
     * (예전처럼 5도 간격 33개 지점을 매 프레임 삼각함수로 구하지 않는다)
     */
    private fun drawHorizon(
        canvas: Canvas, t: OrientationTracker,
        fx: Double, cx: Double, cy: Double, w: Float
    ) {
        val camAz = Math.toRadians(t.cameraAzimuthDeg)
        val d = Math.toRadians(30.0)
        t.toCameraFrame(sin(camAz - d), cos(camAz - d), 0.0, vec)
        t.toCameraFrame(sin(camAz + d), cos(camAz + d), 0.0, vec2)
        if (vec[1] <= 0.08 || vec2[1] <= 0.08) return

        val x1 = cx + fx * vec[0] / vec[1]
        val y1 = cy - fx * vec[2] / vec[1]
        val x2 = cx + fx * vec2[0] / vec2[1]
        val y2 = cy - fx * vec2[2] / vec2[1]
        val dx = x2 - x1
        val dy = y2 - y1
        val len = kotlin.math.hypot(dx, dy)
        if (len < 1.0) return
        val ext = (w * 2.0) / len          // 화면을 덮을 만큼 양쪽으로 연장
        canvas.drawLine(
            (x1 - dx * ext).toFloat(), (y1 - dy * ext).toFloat(),
            (x2 + dx * ext).toFloat(), (y2 + dy * ext).toFloat(), horizonPaint
        )
    }

    /** 화면 위쪽에 방위 눈금(N/NE/E …)을 그린다 */
    private fun drawCompass(
        canvas: Canvas, t: OrientationTracker, fx: Double, cx: Double, w: Float
    ) {
        val y = 22 * dp
        for (i in 0 until 8) {
            t.toCameraFrame(compassDir[i * 2], compassDir[i * 2 + 1], 0.0, vec)
            if (vec[1] <= 0.08) continue
            val x = (cx + fx * vec[0] / vec[1]).toFloat()
            if (x < 0 || x > w) continue
            compassPaint.color =
                if (i == 0) Color.rgb(255, 120, 110) else Color.argb(220, 255, 255, 255)
            canvas.drawText(COMPASS_NAMES[i], x, y, compassPaint)
            canvas.drawLine(x, y + 3 * dp, x, y + 9 * dp, linePaint)
        }
    }

    private fun drawMessage(canvas: Canvas, text: String) {
        val w = width.toFloat()
        val y = height * 0.5f
        val tw = msgPaint.measureText(text)
        tmpRect.set(w / 2 - tw / 2 - 12 * dp, y - 16 * dp, w / 2 + tw / 2 + 12 * dp, y + 10 * dp)
        canvas.drawRoundRect(tmpRect, 8 * dp, 8 * dp, msgBg)
        canvas.drawText(text, w / 2, y + 2 * dp, msgPaint)
    }

    // ── 터치 ──

    /** 두 손가락으로 확대/축소할 때 호출 (요청 배율) */
    var onZoomRequest: ((Float) -> Unit)? = null

    private val scaleDetector = android.view.ScaleGestureDetector(
        context,
        object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: android.view.ScaleGestureDetector): Boolean {
                onZoomRequest?.invoke(zoomRatio * detector.scaleFactor)
                return true
            }
        }
    )

    private val touchSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var dragging = false

    /** 이번 터치에 손가락이 둘 이상 닿았는지 (확대 제스처를 탭/끌기로 오인하지 않기 위함) */
    private var multiTouch = false
    private var dragStartHeading = 0.0
    private var dragStartPitch = 0.0

    /** 마지막으로 그릴 때 쓴 초점거리(px) — 끌어서 보정할 때 각도 환산에 쓴다 */
    private var lastFx = 1000.0

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        if (event.pointerCount > 1) multiTouch = true

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                dragging = false
                multiTouch = false
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                multiTouch = true
                dragging = false          // 확대 중에는 방향 보정으로 넘어가지 않는다
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (multiTouch || scaleDetector.isInProgress) return true
                val dx = event.x - downX
                val dy = event.y - downY
                if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                    dragging = true
                    dragStartHeading = headingOffsetDeg
                    dragStartPitch = pitchOffsetDeg
                }
                if (dragging) {
                    // 화면에서 끈 픽셀 → 각도 (핀홀 투영의 역산)
                    headingOffsetDeg = (dragStartHeading + Math.toDegrees(dx / lastFx))
                        .coerceIn(-MAX_HEADING_OFFSET, MAX_HEADING_OFFSET)
                    pitchOffsetDeg = (dragStartPitch + Math.toDegrees(-dy / lastFx))
                        .coerceIn(-MAX_PITCH_OFFSET, MAX_PITCH_OFFSET)
                    rebuildCache()
                    requestRedraw()
                }
                return true
            }
        }
        if (event.actionMasked == MotionEvent.ACTION_UP) {
            if (multiTouch) {             // 확대 제스처였으면 탭·보정으로 처리하지 않는다
                multiTouch = false
                dragging = false
                return true
            }
            if (dragging) {
                dragging = false
                onCalibrationChanged?.invoke(headingOffsetDeg, pitchOffsetDeg)
                return true
            }
            // 기준점 맞추기 모드: 누른 지점의 방향을 알려주고 모드를 끝낸다
            if (alignPrompt != null) {
                val dir = directionAt(event.x, event.y)
                alignPrompt = null
                requestRedraw()
                if (dir != null) onAlignTap?.invoke(dir[0], dir[1])
                return true
            }
            val x = event.x
            val y = event.y
            var hit: Peak? = null
            for (s in 0 until slotCount) {
                if (slotRect[s].contains(x, y)) {
                    hit = slotPeak[s]
                    break
                }
            }
            if (hit == null) {
                var best = Float.MAX_VALUE
                for (s in 0 until slotCount) {
                    val d = abs(slotAnchorX[s] - x) + abs(slotAnchorY[s] - y)
                    if (d < best && abs(slotAnchorX[s] - x) < 30 * dp &&
                        abs(slotAnchorY[s] - y) < 30 * dp
                    ) {
                        best = d
                        hit = slotPeak[s]
                    }
                }
            }
            if (hit != null) {
                performClick()
                onPeakClick?.invoke(hit)
                return true
            }
        }
        return event.action == MotionEvent.ACTION_DOWN || super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()

    private companion object {
        /** 행렬 9개 성분의 총 변화량 임계값 (약 0.1도) */
        const val MOVE_EPS = 0.004f
        val COMPASS_NAMES = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")

        /** 사용자 보정 한계 — 이보다 크게 틀어지면 센서 문제이지 보정으로 덮을 일이 아니다 */
        const val MAX_HEADING_OFFSET = 45.0
        const val MAX_PITCH_OFFSET = 15.0
    }
}
