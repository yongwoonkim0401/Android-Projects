package com.example.camruler

import android.Manifest
import android.app.Dialog
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Range
import android.util.Size
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlin.math.abs
import kotlin.math.tan

/** 퍼팅 한 번을 읽는 세 단계 */
enum class Step { SLOPE, DISTANCE, LINE }

/**
 * 그린에서 퍼팅 라인을 읽는 화면.
 *
 * 세 단계로 나뉜다.
 *
 *   1) 경사 — 폰을 공 옆 그린에 **윗변이 홀을 향하게** 내려놓는다. 중력 센서가 그 자리의
 *      오르막/내리막과 좌우 경사를 바로 준다([GreenSlope]). 카메라는 쓰지 않는다.
 *   2) 거리 — 공 뒤에 서서 홀을 조준한다. 카메라 높이와 내림각으로 거리를 낸다([Geometry]).
 *      1)에서 잰 경사를 넣어 기울어진 그린 기준으로 보정한다.
 *   3) 라인 — 두 값으로 공의 운동을 적분해 조준점과 세기를 낸다([Putt]).
 *
 * 갤럭시 S23 울트라에서 쓸 수 있는 것들:
 *   - 3배·10배 광학 망원으로 바꿔 먼 홀도 정확히 조준한다(확대 버튼).
 *   - S펜 버튼이나 볼륨 키로 폰을 흔들지 않고 측정한다.
 *   - 후면 ToF 센서는 없는 기종이라 거리는 각도 삼각법으로 낸다.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var overlay: MeasureOverlayView
    private lateinit var puttView: PuttView
    private lateinit var resultText: TextView
    private lateinit var hintText: TextView
    private lateinit var zoomButton: Button
    private lateinit var measureButton: Button
    private lateinit var stepGroup: RadioGroup

    private lateinit var tracker: OrientationTracker
    private lateinit var slopeSensor: GreenSlope

    private var boundPreview: Preview? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private val ui = Handler(Looper.getMainLooper())

    private var step = Step.SLOPE

    /** 잰 값들 */
    private var slope: GreenSlope.Reading? = null
    private var distance: Geometry.Result? = null
    private var advice: Putt.Advice? = null

    // 센서 갱신마다 읽히는 값이라 설정에서 읽어와 들고 있는다
    private var eyeH = 1.50
    private var tiltOff = 0.0
    private var stimp = 9.0
    private var margin = 0.35

    /** 다음 측정 버튼을 보정에 쓸 때의 종류 */
    private sealed class Calib {
        /** 거리를 아는 지면 지점으로 카메라 높이(+두 점이면 수평 0점)를 구한다 */
        class Distance(val near: Double, val far: Double?) : Calib() {
            var nearElDeg = Double.NaN
        }

        /** 카메라와 같은 높이의 지점을 조준해 수평 0점을 잡는다 */
        object Tilt : Calib()

        /** 폰을 눕혔을 때 기기가 기울어 있는 정도를 잡는다(180° 두 번 재기) */
        class SlopeBias : Calib() {
            var firstX = Double.NaN
            var firstY = Double.NaN
        }
    }

    private var calib: Calib? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        previewView = findViewById(R.id.preview)
        overlay = findViewById(R.id.overlay)
        puttView = findViewById(R.id.putt)
        resultText = findViewById(R.id.result)
        hintText = findViewById(R.id.hint)
        zoomButton = findViewById(R.id.btn_zoom)
        measureButton = findViewById(R.id.btn_measure)
        stepGroup = findViewById(R.id.steps)

        previewView.scaleType = PreviewView.ScaleType.FILL_CENTER
        previewView.implementationMode = PreviewView.ImplementationMode.PERFORMANCE

        tracker = OrientationTracker(this) { displayRotation() }
        tracker.onUpdate = {
            updateAimLive()
            overlay.onOrientationChanged()
        }
        overlay.setTracker(tracker)

        slopeSensor = GreenSlope(this)
        slopeSensor.onUpdate = { updateSlopeLive() }

        loadPrefs()

        stepGroup.setOnCheckedChangeListener { _, id ->
            val next = when (id) {
                R.id.step_distance -> Step.DISTANCE
                R.id.step_line -> Step.LINE
                else -> Step.SLOPE
            }
            if (next != step) goTo(next)
        }

        zoomButton.setOnClickListener { cycleZoom() }
        measureButton.setOnClickListener { measure() }
        findViewById<Button>(R.id.btn_manual).setOnClickListener { askManualDistance() }
        findViewById<Button>(R.id.btn_reset).setOnClickListener { resetPutt() }
        findViewById<Button>(R.id.btn_settings).setOnClickListener { showSettings() }

        if (!tracker.available()) toast("이 기기에는 자세 센서가 없어 거리를 잴 수 없습니다")
        if (!slopeSensor.available()) toast("이 기기에는 중력 센서가 없어 경사를 잴 수 없습니다")
        if (!hasCameraPermission()) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 100)
        }
        goTo(Step.SLOPE)
    }

    override fun onResume() {
        super.onResume()
        loadPrefs()
        resumed = true
        idle = false
        updateSensing()
        armIdleTimer()
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        ui.removeCallbacks(idleRunnable)
        updateSensing()
    }

    /** 설정값을 필드로 옮겨 담는다(센서 갱신 경로에서 매번 SharedPreferences 를 뒤지지 않도록) */
    private fun loadPrefs() {
        eyeH = Prefs.eyeHeightM(this).toDouble()
        tiltOff = Prefs.tiltOffsetDeg(this).toDouble()
        stimp = Prefs.stimpFeet(this).toDouble()
        margin = Prefs.holeMarginM(this).toDouble()
        overlay.tiltOffsetDeg = tiltOff
        overlay.setFovAdjust(Prefs.fovAdjustDeg(this))
        slopeSensor.bias = Prefs.slopeBias(this)
    }

    // ── 단계 전환 ──

    private fun goTo(next: Step) {
        step = next
        val id = when (step) {
            Step.SLOPE -> R.id.step_slope
            Step.DISTANCE -> R.id.step_distance
            Step.LINE -> R.id.step_line
        }
        if (stepGroup.checkedRadioButtonId != id) {
            findViewById<RadioButton>(id).isChecked = true
        }

        val aiming = step == Step.DISTANCE
        puttView.visibility = if (aiming) View.GONE else View.VISIBLE
        overlay.aiming = aiming
        zoomButton.visibility = if (aiming) View.VISIBLE else View.GONE
        puttView.mode = if (step == Step.LINE) PuttView.Mode.LINE else PuttView.Mode.SLOPE
        if (step == Step.LINE) {
            solveLine()
            puttView.showLine(advice)
        }
        measureButton.text = when (step) {
            Step.SLOPE -> "경사 측정"
            Step.DISTANCE -> "거리 측정"
            Step.LINE -> "다시 읽기"
        }
        if (step != Step.SLOPE) {
            slopeFirst = null
            puttView.note = null
        } else {
            updateSlopeStageUi()
        }
        updateSensing()
        updateResultText()
        updateHint()
    }

    private fun resetPutt() {
        slope = null
        distance = null
        advice = null
        calib = null
        goTo(Step.SLOPE)
        toast("처음부터 다시 읽습니다")
    }

    // ── 측정 ──

    private fun measure() {
        when {
            calib != null -> runCalibration()
            step == Step.SLOPE -> measureSlope()
            step == Step.DISTANCE -> measureDistance()
            else -> goTo(Step.SLOPE)
        }
    }

    /**
     * 경사 측정.
     *
     * 정밀 측정(기본)은 같은 자리에서 폰을 180° 돌려 두 번 잰다. 폰을 수직축으로 반 바퀴
     * 돌리면 **바닥의 경사는 폰 기준으로 부호가 뒤집히지만 기기 자신의 기울기는 그대로**이므로
     *
     *   r₁ = s + b,  r₂ = −s + b   →   s = (r₁ − r₂)/2,   b = (r₁ + r₂)/2
     *
     * 로 진짜 경사 s 와 기기 기울기 b 가 동시에 나온다. 저장해 둔 0점을 믿지 않아도 되고,
     * 재는 김에 그 0점을 새로 갱신해 두므로 케이스를 바꿔도 저절로 맞는다.
     */
    private fun measureSlope() {
        if (!slopeSensor.hasData) {
            toast("중력 센서 준비 중입니다")
            return
        }
        if (!slopeSensor.laidFlat()) {
            toast("폰을 화면이 위로 오게 그린에 내려놓으세요")
            return
        }
        if (!slopeSensor.steady()) {
            toast("폰이 흔들립니다. 손을 떼고 잠시 기다리세요")
            return
        }
        if (!Prefs.preciseSlope(this)) {
            slope = slopeSensor.averageReading()
            advice = null
            goTo(Step.DISTANCE)
            return
        }

        val raw = slopeSensor.averageReading(raw = true)
        val first = slopeFirst
        if (first == null) {
            slopeFirst = raw
            updateSlopeStageUi()
            toast("1/2 완료 — 폰을 제자리에서 180° 돌려 놓고 다시 측정하세요")
            return
        }
        val s = GreenSlope.Reading(
            (first.alongGrade - raw.alongGrade) / 2,
            (first.crossGrade - raw.crossGrade) / 2
        )
        // 두 값의 평균은 기기 자신의 기울기다. 다음번 간편 측정을 위해 갱신해 둔다.
        val bx = (first.crossGrade + raw.crossGrade) / 2
        val by = (first.alongGrade + raw.alongGrade) / 2
        if (abs(bx) < 0.08 && abs(by) < 0.08) Prefs.setSlopeBias(this, bx, by)
        slopeFirst = null
        slope = s
        advice = null
        loadPrefs()
        goTo(Step.DISTANCE)
    }

    /** 정밀 측정 1/2 를 마친 상태 (센서 원본값) */
    private var slopeFirst: GreenSlope.Reading? = null

    private fun updateSlopeStageUi() {
        val precise = Prefs.preciseSlope(this)
        measureButton.text = when {
            !precise -> "경사 측정"
            slopeFirst == null -> "경사 측정 1/2"
            else -> "경사 측정 2/2"
        }
        puttView.note = when {
            !precise -> null
            slopeFirst == null -> "① 지금 자리에서 측정"
            else -> "② 폰을 제자리에서 180° 돌려 놓고 측정"
        }
        updateHint()
    }

    private fun measureDistance() {
        if (!tracker.hasData) {
            toast("자세 센서 준비 중입니다")
            return
        }
        // 버튼을 누르는 순간의 한 값 대신 직전 0.4초를 평균낸다(손 떨림 완화)
        val aim = tracker.recentAim(400L)
        val dep = -(aim.elDeg + tiltOff)
        val sigma = Geometry.aimSigmaDeg(aim.jitterDeg)
        val r = Geometry.distanceOnSlope(eyeH, dep, slope?.alongGrade ?: 0.0, sigma)
        if (r == null) {
            toast("홀 바닥을 조준하세요. 수평에 가까우면 거리를 낼 수 없습니다")
            return
        }
        distance = r
        goTo(Step.LINE)
    }

    /** 걸음이나 캐디 정보로 이미 아는 거리를 그냥 넣는다 */
    private fun askManualDistance() {
        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or
                    android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            hint = "7.0"
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("거리 직접 입력")
            .setMessage("공에서 홀까지의 거리(m)를 넣으세요.")
            .setView(input)
            .setPositiveButton("확인") { _, _ ->
                val d = input.text.toString().trim().toDoubleOrNull()
                if (d == null || d < 0.3 || d > 40.0) {
                    toast("0.3~40 m 사이의 거리를 넣으세요")
                    return@setPositiveButton
                }
                distance = Geometry.Result(d, 0.0, null)
                goTo(Step.LINE)
            }
            .setNegativeButton("취소", null)
            .show()
        watchDialog(dialog)
    }

    private fun solveLine() {
        val d = distance
        val s = slope
        advice = if (d == null) null
        else Putt.solve(d.distanceM, s?.alongGrade ?: 0.0, s?.crossGrade ?: 0.0, stimp, margin)
    }

    // ── 화면 표시 ──

    private fun updateResultText() {
        val s = slope
        val d = distance
        val a = advice
        resultText.text = when {
            calib != null -> resultText.text.toString()

            step == Step.LINE && a != null -> {
                val side = if (a.aimRight) "오른쪽" else "왼쪽"
                "홀 %s %.0f cm 조준   ·   평지 %.1f m 세기".format(
                    side, abs(a.aimOffsetM) * 100, a.flatEquivalentM
                )
            }

            step == Step.LINE && d != null -> "라인을 풀 수 없습니다. 거리와 경사를 다시 재세요"

            step == Step.DISTANCE && d != null ->
                "거리 %s ±%s".format(Geometry.fmtM(d.distanceM), Geometry.fmtErr(d.distErrM))

            step == Step.SLOPE && s != null ->
                "경사 %.1f%% (%s %.1f%% · %s %.1f%%)".format(
                    s.totalGrade * 100,
                    if (s.alongGrade >= 0) "오르막" else "내리막", abs(s.alongGrade) * 100,
                    if (s.crossGrade >= 0) "오른쪽 높음" else "왼쪽 높음", abs(s.crossGrade) * 100
                )

            else -> "—"
        }
        if (step == Step.LINE && a?.warning != null) {
            resultText.text = "${resultText.text}\n⚠ ${a.warning}"
        }
    }

    private var lastHint = ""

    private fun updateHint(extra: String? = null) {
        val text = extra ?: when {
            calib != null -> calibHint()
            step == Step.SLOPE -> {
                val stage = if (!Prefs.preciseSlope(this)) ""
                else if (slopeFirst == null) " (1/2)" else " · 180° 돌려서 (2/2)"
                "폰 윗변이 홀을 향하게 그린 위에 내려놓으세요$stage · 그린 %.0f피트".format(stimp)
            }

            step == Step.DISTANCE -> {
                val s = slope
                val slopeNote = if (s == null) "경사 미측정" else
                    "%s %.1f%%".format(
                        if (s.alongGrade >= 0) "오르막" else "내리막", abs(s.alongGrade) * 100
                    )
                "공 바로 뒤에 서서 홀 안쪽 바닥을 조준 · $slopeNote · 카메라 %.2f m".format(eyeH)
            }

            else -> {
                val a = advice
                if (a == null) "경사와 거리를 먼저 재세요"
                else "%s %.0f cm · 홀 %.0f cm 지나가는 세기 · 그린 %.0f피트".format(
                    if (a.riseM >= 0) "오르막" else "내리막", abs(a.riseM) * 100,
                    margin * 100, stimp
                )
            }
        }
        if (text != lastHint) {
            lastHint = text
            hintText.text = text
        }
    }

    private fun calibHint(): String = when (val c = calib) {
        is Calib.Distance ->
            if (c.far != null && c.nearElDeg.isNaN()) "보정 1) %.2f m 앞 바닥을 조준하고 측정".format(c.near)
            else if (c.far != null) "보정 2) %.2f m 앞 바닥을 조준하고 측정".format(c.far)
            else "보정: %.2f m 앞 바닥을 조준하고 측정".format(c.near)

        is Calib.Tilt -> "보정: 카메라와 같은 높이의 지점을 조준하고 측정"
        is Calib.SlopeBias ->
            if (c.firstX.isNaN()) "보정 1) 평평한 곳에 폰을 놓고 측정"
            else "보정 2) 폰을 제자리에서 180° 돌려 놓고 측정"

        else -> ""
    }

    // 실시간 표시는 센서가 값을 보낼 때만 갱신한다(폴링 타이머 없음)

    private var lastLiveAt = 0L

    private fun updateAimLive() {
        if (step != Step.DISTANCE) return
        val now = SystemClock.uptimeMillis()
        if (now - lastLiveAt < 120) return
        lastLiveAt = now
        if (!tracker.hasData) return
        val aim = tracker.recentAim(300L)
        val dep = -(aim.elDeg + tiltOff)
        val sigma = Geometry.aimSigmaDeg(aim.jitterDeg)
        overlay.steady = aim.jitterDeg < OrientationTracker.STEADY_LIMIT_DEG
        overlay.reticleText = if (calib != null) "보정 조준 중" else {
            val r = Geometry.distanceOnSlope(eyeH, dep, slope?.alongGrade ?: 0.0, sigma)
            if (r == null) "홀 바닥을 조준하세요" else Geometry.fmtM(r.distanceM)
        }
    }

    private fun updateSlopeLive() {
        if (step != Step.SLOPE) return
        val now = SystemClock.uptimeMillis()
        if (now - lastLiveAt < 120) return
        lastLiveAt = now
        val r = slopeSensor.reading()
        puttView.showSlope(
            r.alongGrade, r.crossGrade, slopeSensor.steady(), slopeSensor.laidFlat()
        )
    }

    // ── 전력: 카메라·센서를 켜 두는 시간 자체를 줄인다 ──
    //
    // 단계마다 필요한 부품이 다르다. 경사를 잴 때는 카메라가 필요 없고, 라인을 보는 동안에는
    // 센서가 하나도 필요 없다. 그래서 단계에 맞는 것만 켠다.
    // 그 위에 대기 모드가 있다. 조작이 없으면 전부 내려놓고 화면 꺼짐 잠금까지 푼다.

    private var resumed = false
    private var idle = false
    private var dialogOpen = 0
    private var sensingActive = false
    private var aimActive = false
    private var slopeActive = false

    private val idleRunnable = Runnable { enterIdle() }

    private fun updateSensing() {
        val want = resumed && !idle && dialogOpen == 0
        val wantAim = want && (step == Step.DISTANCE)
        val wantSlope = want && (step == Step.SLOPE)

        // 이미 돌고 있는 센서를 다시 등록하지 않는다(등록/해제 자체가 비싸다)
        if (wantAim != aimActive) {
            aimActive = wantAim
            if (wantAim) tracker.start() else tracker.stop()
        }
        if (wantAim && hasCameraPermission()) startCamera() else if (!wantAim) stopCamera()
        if (wantSlope != slopeActive) {
            slopeActive = wantSlope
            if (wantSlope) slopeSensor.start() else slopeSensor.stop()
        }

        if (want != sensingActive) {
            sensingActive = want
            if (want) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                overlay.idleText = null
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
        if (!want && idle) overlay.idleText = "절전 대기 중 — 화면을 누르면 다시 시작합니다"
    }

    private fun enterIdle() {
        if (!resumed || idle || dialogOpen > 0) return
        idle = true
        updateSensing()
    }

    private fun armIdleTimer() {
        ui.removeCallbacks(idleRunnable)
        val sec = Prefs.idleTimeoutSec(this)
        if (sec > 0 && resumed) ui.postDelayed(idleRunnable, sec * 1000L)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            val wasIdle = idle
            idle = false
            armIdleTimer()
            if (wasIdle) {
                updateSensing()
                return true          // 깨우는 터치는 버튼까지 누르지 않는다
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    /**
     * S펜 버튼·볼륨 키·블루투스 리모컨으로 측정.
     * 화면의 버튼을 누르면 그 순간 폰이 흔들려 조준이 틀어지는데, 원격 버튼은 그렇지 않다.
     * (S펜은 설정에서 '에어 액션'이 켜져 있어야 키 이벤트가 온다)
     */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN,
            KeyEvent.KEYCODE_CAMERA, KeyEvent.KEYCODE_HEADSETHOOK,
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                idle = false
                armIdleTimer()
                updateSensing()
                measure()
                true
            }

            else -> super.onKeyDown(keyCode, event)
        }
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN,
        KeyEvent.KEYCODE_CAMERA, KeyEvent.KEYCODE_HEADSETHOOK -> true
        else -> super.onKeyUp(keyCode, event)
    }

    /** 대화상자를 띄우는 동안에는 센서를 내려놓는다 */
    private fun watchDialog(dialog: Dialog) {
        dialogOpen++
        updateSensing()
        dialog.setOnDismissListener {
            dialogOpen--
            // 설정 → 보정 입력처럼 곧바로 다음 대화상자가 열리는 경우가 있어 조금 기다린다
            ui.postDelayed({ updateSensing(); armIdleTimer() }, 250)
        }
    }

    // ── 권한 ──

    private fun hasCameraPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 100) {
            if (hasCameraPermission()) updateSensing()
            else toast("거리를 조준으로 재려면 카메라 권한이 필요합니다")
        }
    }

    // ── 카메라 ──

    /**
     * 프리뷰는 "조준선을 맞출 수 있을 만큼"만 있으면 된다.
     * 측정은 화면 중앙 한 점의 각도로만 이루어지고 화각은 실제 해상도를 읽어서 계산하므로,
     * 해상도와 프레임레이트를 낮춰도 결과는 달라지지 않는다.
     */
    private fun startCamera() {
        if (boundPreview != null) return
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (step != Step.DISTANCE || !sensingActive) return@addListener
            try {
                val provider = future.get()
                cameraProvider = provider
                val preview = Preview.Builder()
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setResolutionStrategy(
                                ResolutionStrategy(
                                    Size(960, 720),
                                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                                )
                            )
                            .build()
                    )
                    .setTargetFrameRate(Range(15, 20))
                    .build()
                preview.targetRotation = displayRotation()
                preview.setSurfaceProvider(previewView.surfaceProvider)
                provider.unbindAll()
                camera = provider.bindToLifecycle(
                    this, CameraSelector.DEFAULT_BACK_CAMERA, preview
                )
                boundPreview = preview
                applyZoom(zoomRatio)
                scheduleGeometryUpdate(6)
            } catch (e: Exception) {
                toast("카메라를 열 수 없습니다: ${e.message}")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun stopCamera() {
        if (boundPreview == null && camera == null) return
        cameraProvider?.unbindAll()
        boundPreview = null
        camera = null
    }

    // ── 조준 확대 ──
    //
    // S23 울트라는 3배·10배 광학 망원을 갖고 있어서, 배율을 올리면 잘라 늘리는 대신
    // 실제로 망원 렌즈로 넘어간다. 10 m 밖 홀을 조준할 때 차이가 크다.
    // 측정에는 영향이 없다(조준선은 언제나 광축이고 각도는 자세 센서에서 온다).
    // 다만 화면이 담는 화각이 배율만큼 좁아지므로 오버레이용 초점거리에는 배율을 곱한다.

    private var zoomRatio = 1f

    private fun cycleZoom() {
        val max = camera?.cameraInfo?.zoomState?.value?.maxZoomRatio ?: 1f
        val next = ZOOM_STEPS.firstOrNull { it > zoomRatio + 0.01f && it <= max + 0.01f } ?: 1f
        applyZoom(next)
        if (max <= 1.01f) toast("이 카메라는 확대를 지원하지 않습니다")
    }

    private fun applyZoom(ratio: Float) {
        val cam = camera
        val max = cam?.cameraInfo?.zoomState?.value?.maxZoomRatio ?: 1f
        val r = ratio.coerceIn(1f, maxOf(1f, max))
        zoomRatio = r
        cam?.cameraControl?.setZoomRatio(r)
        overlay.zoomRatio = r.toDouble()
        zoomButton.text = "%.0f×".format(r)
    }

    /** 프리뷰 해상도는 바인딩 직후엔 아직 정해지지 않을 수 있어 잠시 재시도한다 */
    private fun scheduleGeometryUpdate(retries: Int) {
        val preview = boundPreview ?: return
        if (preview.resolutionInfo != null || retries <= 0) applyPreviewGeometry(preview)
        else ui.postDelayed({ scheduleGeometryUpdate(retries - 1) }, 300)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        boundPreview?.targetRotation = displayRotation()
        tracker.onDisplayRotationChanged()
        scheduleGeometryUpdate(3)
    }

    private fun applyPreviewGeometry(preview: Preview) {
        val info = preview.resolutionInfo
        val res = info?.resolution
        val rot = info?.rotationDegrees ?: 90
        val swap = (rot % 180) == 90

        val sensorAspect = if (res != null && res.height > 0)
            res.width.toDouble() / res.height else 4.0 / 3.0
        val fov = CameraFov.backCamera(this, sensorAspect)

        val imgW = if (res == null) 720 else if (swap) res.height else res.width
        val imgH = if (res == null) 960 else if (swap) res.width else res.height
        val hfov = if (swap) fov.verticalDeg else fov.horizontalDeg
        overlay.setPreviewGeometry(imgW, imgH, hfov)
    }

    @Suppress("DEPRECATION")
    private fun displayRotation(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display?.rotation ?: Surface.ROTATION_0
        else windowManager.defaultDisplay.rotation

    // ── 보정 ──

    private fun runCalibration() {
        when (val c = calib) {
            is Calib.Distance -> calibrateDistance(c)
            is Calib.Tilt -> calibrateTilt()
            is Calib.SlopeBias -> calibrateSlopeBias(c)
            else -> {}
        }
    }

    /**
     * 거리 보정: 평평한 바닥에서 줄자로 잰 지점을 조준해 `h = d·tan θ` 로 렌즈 높이를 거꾸로 구한다.
     * 거리가 다른 두 점을 쓰면 조준각의 치우침(수평 0점)까지 분리해 낸다([Geometry.solveTwoPoint]).
     */
    private fun calibrateDistance(c: Calib.Distance) {
        val aim = tracker.recentAim(400L)
        val dep = -(aim.elDeg + tiltOff)
        if (dep < Geometry.MIN_DEPRESSION_DEG) {
            toast("바닥 쪽을 조준하세요")
            return
        }
        if (c.far != null && c.nearElDeg.isNaN()) {
            c.nearElDeg = aim.elDeg
            updateHint()
            toast("가까운 점 완료 — 이제 %.2f m 지점을 조준하세요".format(c.far))
            return
        }
        if (c.far == null) {
            val h = c.near * tan(Math.toRadians(dep))
            if (h < 0.15 || h > 3.0) {
                toast("보정 결과(%.2f m)가 이상합니다. 거리와 조준 지점을 확인하세요".format(h))
                return
            }
            Prefs.setEyeHeightM(this, h.toFloat())
            toast("카메라 높이를 %.2f m 로 보정했습니다".format(h))
        } else {
            val r = Geometry.solveTwoPoint(c.near, c.nearElDeg, c.far, aim.elDeg)
            if (r == null) {
                toast("두 조준이 서로 맞지 않습니다. 거리와 조준 지점을 확인하고 다시 하세요")
                c.nearElDeg = Double.NaN
                updateHint()
                return
            }
            Prefs.setEyeHeightM(this, r[0].toFloat())
            Prefs.setTiltOffsetDeg(this, r[1].toFloat())
            toast("카메라 높이 %.2f m · 수평 %+.2f° 로 보정했습니다".format(r[0], r[1]))
        }
        finishCalibration()
    }

    private fun calibrateTilt() {
        val aim = tracker.recentAim(400L)
        val off = -aim.elDeg
        if (abs(off) > Geometry.MAX_TILT_DEG) {
            toast("보정값(%.1f°)이 너무 큽니다. 조준 지점을 확인하세요".format(off))
            return
        }
        Prefs.setTiltOffsetDeg(this, off.toFloat())
        toast("수평을 %+.2f° 로 보정했습니다".format(off))
        finishCalibration()
    }

    /**
     * 눕힘 0점: 카메라가 튀어나온 폰은 바닥에 놓으면 렌즈에 걸려 기울어진다.
     * 같은 자리에서 폰을 180° 돌려 두 번 재면, 바닥의 경사는 폰 기준으로 부호가 뒤집히지만
     * 기기 자신의 기울기는 그대로다. 그래서 두 값의 평균이 곧 기기 바이어스다.
     * 수평인 바닥을 따로 찾을 필요가 없다는 것이 이 방법의 장점이다.
     */
    private fun calibrateSlopeBias(c: Calib.SlopeBias) {
        if (!slopeSensor.laidFlat()) {
            toast("폰을 화면이 위로 오게 평평한 곳에 놓으세요")
            return
        }
        if (!slopeSensor.steady()) {
            toast("폰이 흔들립니다. 손을 떼고 잠시 기다리세요")
            return
        }
        val raw = slopeSensor.averageReading(raw = true)
        if (c.firstX.isNaN()) {
            c.firstX = raw.crossGrade
            c.firstY = raw.alongGrade
            updateHint()
            toast("1차 완료 — 폰을 제자리에서 180° 돌려 놓고 다시 측정하세요")
            return
        }
        val bx = (c.firstX + raw.crossGrade) / 2
        val by = (c.firstY + raw.alongGrade) / 2
        if (abs(bx) > 0.08 || abs(by) > 0.08) {
            toast("보정값이 너무 큽니다(%.1f%%, %.1f%%). 180° 돌려 같은 자리에 놓았는지 확인하세요"
                .format(bx * 100, by * 100))
            return
        }
        Prefs.setSlopeBias(this, bx, by)
        toast("눕힘 0점을 잡았습니다 (%.2f%%, %.2f%%)".format(bx * 100, by * 100))
        finishCalibration()
    }

    private fun finishCalibration() {
        calib = null
        loadPrefs()
        updateHint()
        updateResultText()
    }

    // ── 설정 ──

    private fun showSettings() {
        val view = layoutInflater.inflate(R.layout.dialog_settings, null)
        val eye = view.findViewById<EditText>(R.id.eye_height)
        val tilt = view.findViewById<TextView>(R.id.tilt_value)
        val bias = view.findViewById<TextView>(R.id.bias_value)
        val precise = view.findViewById<android.widget.CheckBox>(R.id.precise_slope)
        precise.isChecked = Prefs.preciseSlope(this)
        val stimpBar = view.findViewById<SeekBar>(R.id.stimp)
        val stimpValue = view.findViewById<TextView>(R.id.stimp_value)
        val marginBar = view.findViewById<SeekBar>(R.id.margin)
        val marginValue = view.findViewById<TextView>(R.id.margin_value)
        val fovValue = view.findViewById<TextView>(R.id.fov_value)
        val fovBar = view.findViewById<SeekBar>(R.id.fov_adjust)
        val idleGroup = view.findViewById<RadioGroup>(R.id.idle_group)

        eye.setText("%.2f".format(Prefs.eyeHeightM(this)))
        tilt.text = "현재 %+.2f°".format(Prefs.tiltOffsetDeg(this))
        val b = Prefs.slopeBias(this)
        bias.text = "현재 %+.2f%% / %+.2f%%".format(b.x * 100, b.y * 100)

        // 스팀프 6.0~13.0 피트를 0.5 단위로
        stimpBar.progress = ((Prefs.stimpFeet(this) - 6f) * 2).toInt().coerceIn(0, 14)
        stimpValue.text = "%.1f 피트".format(Prefs.stimpFeet(this))
        stimpBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                stimpValue.text = "%.1f 피트".format(6f + p * 0.5f)
            }

            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })

        // 홀 지나 굴릴 여유 10~80 cm
        marginBar.progress = (Prefs.holeMarginM(this) * 100 - 10).toInt().coerceIn(0, 70)
        marginValue.text = "%.0f cm".format(Prefs.holeMarginM(this) * 100)
        marginBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                marginValue.text = "%d cm".format(p + 10)
            }

            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })

        fovBar.progress = Prefs.fovAdjustDeg(this) + 15
        fovValue.text = "%+d°".format(Prefs.fovAdjustDeg(this))
        fovBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                fovValue.text = "%+d°".format(p - 15)
            }

            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })

        idleGroup.check(
            when (Prefs.idleTimeoutSec(this)) {
                30 -> R.id.idle_30
                180 -> R.id.idle_180
                0 -> R.id.idle_off
                else -> R.id.idle_60
            }
        )

        val save = {
            eye.text.toString().trim().toFloatOrNull()?.let {
                if (it in 0.2f..3.0f) Prefs.setEyeHeightM(this, it)
                else toast("카메라 높이는 0.2~3.0 m 사이여야 합니다")
            }
            Prefs.setPreciseSlope(this, precise.isChecked)
            Prefs.setStimpFeet(this, 6f + stimpBar.progress * 0.5f)
            Prefs.setHoleMarginM(this, (marginBar.progress + 10) / 100f)
            Prefs.setFovAdjustDeg(this, fovBar.progress - 15)
            Prefs.setIdleTimeoutSec(
                this, when (idleGroup.checkedRadioButtonId) {
                    R.id.idle_30 -> 30
                    R.id.idle_180 -> 180
                    R.id.idle_off -> 0
                    else -> 60
                }
            )
            loadPrefs()
            armIdleTimer()
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("설정")
            .setView(view)
            .setPositiveButton("확인") { _, _ ->
                save()
                slopeFirst = null
                when (step) {
                    Step.LINE -> goTo(Step.LINE)
                    Step.SLOPE -> updateSlopeStageUi()
                    else -> updateHint()
                }
            }
            .setNegativeButton("취소", null)
            .show()
        watchDialog(dialog)

        view.findViewById<Button>(R.id.btn_reset_tilt).setOnClickListener {
            Prefs.setTiltOffsetDeg(this, 0f)
            loadPrefs()
            tilt.text = "현재 %+.2f°".format(0f)
        }
        view.findViewById<Button>(R.id.btn_calib_tilt).setOnClickListener {
            save()
            dialog.dismiss()
            startCalibration(Calib.Tilt, Step.DISTANCE)
        }
        view.findViewById<Button>(R.id.btn_calib_height).setOnClickListener {
            save()
            dialog.dismiss()
            askKnownDistance()
        }
        view.findViewById<Button>(R.id.btn_calib_bias).setOnClickListener {
            save()
            dialog.dismiss()
            startCalibration(Calib.SlopeBias(), Step.SLOPE)
        }
    }

    private fun startCalibration(c: Calib, at: Step) {
        calib = c
        goTo(at)
        resultText.text = "보정 중 — 안내대로 조준하고 측정을 누르세요"
        updateHint()
    }

    /**
     * 보정에 쓸 "이미 알고 있는 거리"를 받는다.
     * 두 칸을 다 채우면 카메라 높이와 수평 0점을 함께 풀고, 가까운 점만 채우면 높이만 구한다.
     */
    private fun askKnownDistance() {
        val fields = layoutInflater.inflate(R.layout.dialog_calibrate, null)
        val nearInput = fields.findViewById<EditText>(R.id.calib_near)
        val farInput = fields.findViewById<EditText>(R.id.calib_far)

        val dialog = AlertDialog.Builder(this)
            .setTitle("거리로 보정")
            .setView(fields)
            .setPositiveButton("시작") { _, _ ->
                val near = nearInput.text.toString().trim().toDoubleOrNull()
                val far = farInput.text.toString().trim().toDoubleOrNull()
                if (near == null || near < 0.5 || near > 30.0) {
                    toast("가까운 점은 0.5~30 m 사이여야 합니다")
                    return@setPositiveButton
                }
                if (far != null && (far <= near * 1.2 || far > 60.0)) {
                    toast("먼 점은 가까운 점보다 충분히 멀어야 합니다(60 m 이하)")
                    return@setPositiveButton
                }
                startCalibration(Calib.Distance(near, far), Step.DISTANCE)
            }
            .setNegativeButton("취소", null)
            .show()
        watchDialog(dialog)
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    private companion object {
        /** 확대 배율. S23 울트라의 광학 망원(3배·10배)에 맞춰 잡았다. */
        val ZOOM_STEPS = floatArrayOf(3f, 10f)
    }
}
