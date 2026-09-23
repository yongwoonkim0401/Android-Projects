package com.example.peakfinder

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.view.Surface
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 단말 자세 추적.
 *
 * 회전 벡터 센서로 얻은 자세를 화면 방향에 맞게 remap 해서
 * 다음 세 축을 열(column)로 갖는 3x3 행렬을 만든다.
 *
 *   col0 = 화면 오른쪽,  col1 = 후면 카메라가 보는 방향,  col2 = 화면 위쪽
 *
 * 이 행렬만 있으면 방위각/기울기를 따로 쓰지 않고 한 번의 좌표 변환으로
 * 봉우리 방향을 화면 좌표에 투영할 수 있다(기기를 기울여도 라벨이 맞게 붙는다).
 *
 * 전력: 샘플링 주기를 직접 지정하고(기본 30Hz, 절전 10Hz),
 * 절전 모드에서는 자이로를 쓰지 않는 저전력 센서(GEOMAGNETIC_ROTATION_VECTOR)를 우선 사용한다.
 * 화면 갱신은 이 클래스가 부르는 onUpdate 콜백이 있을 때만 일어난다(폴링 타이머 없음).
 *
 * 방위 정확도: 지자기 센서는 케이스 자석·차량·철골에 쉽게 흔들린다. 그래서
 *  - 자기장 세기를 감시해 간섭을 알리고([magneticInterference])
 *  - 자이로 우선 모드에서는 자기장을 순간 방위에 쓰지 않고(GAME_ROTATION_VECTOR),
 *    지자기 방위는 아주 천천히 기준점(yaw anchor)만 보정한다.
 */
class OrientationTracker(
    context: Context,
    private val displayRotation: () -> Int
) : SensorEventListener {

    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager

    private val fusedSensor: Sensor? = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    /** 자이로 없이 가속도계+지자기만 쓰는 저전력 회전 벡터 */
    private val lowPowerSensor: Sensor? =
        sm.getDefaultSensor(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR)

    /** 자기장을 쓰지 않는 회전 벡터(자이로+가속도). 자기 간섭에 흔들리지 않는 대신 서서히 흐른다. */
    private val gyroSensor: Sensor? = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)

    private val magSensor: Sensor? = sm.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)

    /** 자세가 갱신될 때마다 호출된다(메인 스레드). 화면 갱신 판단은 수신 측에서 한다. */
    var onUpdate: (() -> Unit)? = null

    /** 화면 좌표계로 remap 된 회전 행렬 (world = M * screenFrameVec) */
    val matrix = FloatArray(9)

    var hasData = false
        private set

    /** 자기 센서 정확도 (SensorManager.SENSOR_STATUS_*) */
    var accuracy = SensorManager.SENSOR_STATUS_UNRELIABLE
        private set

    /** 카메라가 향하는 자기 방위각(도). 상태 표시용. */
    val cameraAzimuthDeg: Double
        get() = (Math.toDegrees(atan2(matrix[1].toDouble(), matrix[4].toDouble())) + 360.0) % 360.0

    fun available() = fusedSensor != null || lowPowerSensor != null || gyroSensor != null

    /** 자이로 우선 모드를 쓸 수 있는 기기인지 */
    fun gyroModeAvailable() = gyroSensor != null

    // ── 자기 간섭 감시 ──

    /** 측정된 자기장 세기(µT) */
    var magneticFieldUt = 0f
        private set

    /** 현재 위치에서 기대되는 지자기 세기(µT). 위치를 알면 MainActivity 가 넣어 준다. */
    var expectedFieldUt = 0f

    /**
     * 주변 금속·자석 때문에 자기장이 정상 범위를 벗어났는지.
     * (케이스 자석, 차량, 철골 건물 안에서 흔히 일어난다)
     */
    fun magneticInterference(): Boolean {
        val expected = if (expectedFieldUt > 1f) expectedFieldUt else 50f   // 한국 대략 50µT
        if (magneticFieldUt <= 0f) return false
        return abs(magneticFieldUt - expected) > expected * 0.3f
    }

    /** 나침반 보정이 필요한 상태인지 */
    fun needsCalibration() =
        accuracy == SensorManager.SENSOR_STATUS_UNRELIABLE ||
                accuracy == SensorManager.SENSOR_STATUS_ACCURACY_LOW

    // ── 시작/정지 ──

    private var primary: Sensor? = null
    private var reference: Sensor? = null
    private var gyroMode = false

    /**
     * @param powerSaving 저전력 센서 + 10Hz
     * @param gyroMode 자이로 우선 — 순간 방위는 자이로로, 지자기는 기준점만 천천히 보정
     */
    fun start(powerSaving: Boolean, gyroMode: Boolean = false) {
        stop()
        this.gyroMode = gyroMode && gyroSensor != null
        val periodUs = if (powerSaving) 100_000 else 33_000

        if (this.gyroMode) {
            primary = gyroSensor
            sm.registerListener(this, gyroSensor, periodUs)
            // 지자기 방위는 기준점을 맞추는 데만 쓰므로 느리게 받아도 된다
            reference = fusedSensor ?: lowPowerSensor
            reference?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        } else {
            val sensor = if (powerSaving) (lowPowerSensor ?: fusedSensor)
            else (fusedSensor ?: lowPowerSensor)
            primary = sensor ?: return
            sm.registerListener(this, sensor, periodUs)
        }
        magSensor?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
        rotationDirty = true
    }

    fun stop() {
        if (primary != null || reference != null) {
            sm.unregisterListener(this)
            primary = null
            reference = null
        }
    }

    /** 화면 회전이 바뀌었을 때 호출 (매 이벤트마다 회전값을 조회하지 않기 위한 캐시) */
    fun onDisplayRotationChanged() {
        rotationDirty = true
    }

    /** 자이로 모드의 기준 방위를 지금의 지자기 방위로 다시 맞춘다 */
    fun resetYawAnchor() {
        yawAnchorDeg = Double.NaN
        yawAnchorFrozen = false
        freezeWhenReady = false
    }

    /**
     * 기준 방위를 더 이상 지자기로 보정하지 않는다.
     *
     * 사용자가 아는 대상(봉우리·태양)으로 방위를 정확히 맞춘 뒤에는,
     * 지자기 쪽으로 다시 끌어당기면 애써 맞춘 값이 도로 흐트러진다.
     *
     * 아직 기준점이 잡히기 전이라면(자이로 모드를 막 켠 직후) 바로 얼리지 않는다.
     * 그랬다간 기준 없는 자이로 좌표계에 그대로 묶여 방위가 엉뚱해진다.
     */
    fun freezeYawAnchor() {
        if (yawAnchorDeg.isNaN()) freezeWhenReady = true else yawAnchorFrozen = true
    }

    var yawAnchorFrozen = false
        private set

    private var freezeWhenReady = false

    // ── 쿼터니언 저역 필터 (라벨 떨림 방지) ──
    private val q = FloatArray(4)        // [w, x, y, z]
    private val qNew = FloatArray(4)
    private val rotVec = FloatArray(4)   // [x, y, z, w]
    private val raw = FloatArray(9)
    private val refRaw = FloatArray(9)
    private val refVec = FloatArray(4)

    private var rotationDirty = true
    private var axisX = SensorManager.AXIS_X
    private var axisY = SensorManager.AXIS_Z

    /** 자이로 모드에서 자이로 기준 방위 → 자북 기준으로 돌리는 각도(도) */
    private var yawAnchorDeg = Double.NaN

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_MAGNETIC_FIELD -> {
                val x = event.values[0]
                val y = event.values[1]
                val z = event.values[2]
                magneticFieldUt = sqrt(x * x + y * y + z * z)
                return
            }

            Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR -> {
                if (gyroMode) {
                    updateYawAnchor(event)         // 기준점 보정에만 쓴다
                    return
                }
            }

            Sensor.TYPE_GAME_ROTATION_VECTOR -> {
                if (!gyroMode) return
            }

            else -> return
        }

        SensorManager.getQuaternionFromVector(qNew, event.values)
        if (!hasData) {
            System.arraycopy(qNew, 0, q, 0, 4)
        } else {
            // 부호가 뒤집힌 쿼터니언은 보간 전에 맞춰준다
            var dot = 0f
            for (i in 0..3) dot += q[i] * qNew[i]
            val s = if (dot < 0) -1f else 1f

            // 적응형 필터.
            //
            // 고정된 저역 필터는 가만히 있을 때의 떨림은 잡아 주지만, 기기를 돌릴 때
            // 라벨이 뒤처진다(초당 60도로 돌리면 10도 가까이 밀린다 — "방위가 틀리다"로 보인다).
            // 그래서 한 샘플 사이의 회전량이 클수록 필터를 약하게 해 즉시 따라가게 한다.
            val stepDeg = Math.toDegrees(2.0 * acos(abs(dot).coerceAtMost(1f).toDouble()))
            val a = (SMOOTH_MIN + stepDeg * SMOOTH_GAIN).coerceIn(SMOOTH_MIN, SMOOTH_MAX).toFloat()
            var norm = 0f
            for (i in 0..3) {
                q[i] = q[i] * (1 - a) + s * qNew[i] * a
                norm += q[i] * q[i]
            }
            norm = sqrt(norm)
            if (norm > 1e-6f) for (i in 0..3) q[i] /= norm
        }

        // getRotationMatrixFromVector 는 [x, y, z, w] 순서를 받는다
        rotVec[0] = q[1]
        rotVec[1] = q[2]
        rotVec[2] = q[3]
        rotVec[3] = q[0]
        SensorManager.getRotationMatrixFromVector(raw, rotVec)

        if (rotationDirty) {
            when (displayRotation()) {
                Surface.ROTATION_90 -> {
                    axisX = SensorManager.AXIS_Z; axisY = SensorManager.AXIS_MINUS_X
                }
                Surface.ROTATION_180 -> {
                    axisX = SensorManager.AXIS_MINUS_X; axisY = SensorManager.AXIS_MINUS_Z
                }
                Surface.ROTATION_270 -> {
                    axisX = SensorManager.AXIS_MINUS_Z; axisY = SensorManager.AXIS_X
                }
                else -> {
                    axisX = SensorManager.AXIS_X; axisY = SensorManager.AXIS_Z
                }
            }
            rotationDirty = false
        }
        SensorManager.remapCoordinateSystem(raw, axisX, axisY, matrix)
        if (gyroMode && !yawAnchorDeg.isNaN()) applyYawAnchor()
        hasData = true
        onUpdate?.invoke()
    }

    /**
     * 자이로 기준 방위를 지자기 방위 쪽으로 아주 천천히 끌어당긴다.
     *
     * 순간적인 자기 간섭(차량·철문 앞을 지날 때)에는 반응하지 않고,
     * 자이로가 서서히 흐르는 것만 잡아 준다. 자기 정확도가 낮으면 아예 손대지 않는다.
     */
    private fun updateYawAnchor(event: SensorEvent) {
        if (!hasData || yawAnchorFrozen) return
        if (needsCalibration() || magneticInterference()) return

        SensorManager.getRotationMatrixFromVector(refRaw, toRotVec(event.values))
        // 자북 기준 카메라 방위 (remap 전 원본 행렬에서 -Z 축 방향)
        val magHeading = headingOf(refRaw)
        val gyroHeading = (cameraAzimuthDeg - (if (yawAnchorDeg.isNaN()) 0.0 else yawAnchorDeg))
        var error = magHeading - gyroHeading
        while (error > 180) error -= 360.0
        while (error < -180) error += 360.0

        yawAnchorDeg = if (yawAnchorDeg.isNaN()) {
            error                                   // 처음엔 바로 맞춘다
        } else {
            yawAnchorDeg + ANCHOR_GAIN * error      // 이후에는 아주 천천히
        }

        // 기준점이 잡히기 전에 "고정" 요청이 들어와 있었으면 지금 얼린다
        if (freezeWhenReady) {
            yawAnchorFrozen = true
            freezeWhenReady = false
        }
    }

    /** 원본(remap 전) 회전 행렬에서 후면 카메라가 보는 방위각(도) */
    private fun headingOf(m: FloatArray): Double {
        // 카메라 방향 = -(기기 Z축). 행렬 열2 가 기기 Z축의 월드 성분이다.
        val east = -m[2].toDouble()
        val north = -m[5].toDouble()
        return (Math.toDegrees(atan2(east, north)) + 360.0) % 360.0
    }

    /** 자이로 기준 좌표계를 자북 기준으로 yawAnchorDeg 만큼 돌린다 */
    private fun applyYawAnchor() {
        val yaw = Math.toRadians(yawAnchorDeg)
        val c = cos(yaw).toFloat()
        val s = sin(yaw).toFloat()
        for (i in 0..2) {
            val e = matrix[i]           // 동 성분
            val n = matrix[i + 3]       // 북 성분
            matrix[i] = c * e + s * n
            matrix[i + 3] = -s * e + c * n
        }
    }

    /** 회전 벡터를 [x, y, z, w] 4개짜리로 맞춘다 (기기에 따라 5개를 주기도 한다) */
    private fun toRotVec(values: FloatArray): FloatArray {
        refVec[0] = values[0]
        refVec[1] = values[1]
        refVec[2] = values[2]
        refVec[3] = if (values.size > 3) values[3] else
            sqrt(maxOf(0f, 1f - values[0] * values[0] - values[1] * values[1] - values[2] * values[2]))
        return refVec
    }

    override fun onAccuracyChanged(sensor: Sensor?, acc: Int) {
        when (sensor?.type) {
            Sensor.TYPE_ROTATION_VECTOR,
            Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR,
            Sensor.TYPE_MAGNETIC_FIELD -> accuracy = acc
        }
    }

    /**
     * 진북 기준 방향 벡터(동, 북, 상)를 화면 좌표계로 변환한다.
     * 결과: [오른쪽 성분, 카메라 정면 성분, 화면 위 성분]
     */
    fun toCameraFrame(east: Double, north: Double, up: Double, out: DoubleArray) {
        out[0] = matrix[0] * east + matrix[3] * north + matrix[6] * up
        out[1] = matrix[1] * east + matrix[4] * north + matrix[7] * up
        out[2] = matrix[2] * east + matrix[5] * north + matrix[8] * up
    }

    private companion object {
        /** 정지 상태의 떨림을 잡는 최소 계수 (작을수록 부드럽다) */
        const val SMOOTH_MIN = 0.15

        /** 빠르게 돌릴 때의 최대 계수 (1에 가까울수록 지연 없이 즉시 따라간다) */
        const val SMOOTH_MAX = 0.85

        /** 한 샘플 회전량 1도당 계수 증가분 */
        const val SMOOTH_GAIN = 0.3

        /** 자이로 기준점을 지자기 방위 쪽으로 끌어당기는 세기 (작을수록 간섭에 둔감) */
        const val ANCHOR_GAIN = 0.01
    }
}
