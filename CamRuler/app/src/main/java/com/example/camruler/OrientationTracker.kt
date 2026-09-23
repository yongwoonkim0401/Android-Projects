package com.example.camruler

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import android.view.Surface
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * 단말 자세 추적.
 *
 * 회전 벡터 센서로 얻은 자세를 화면 방향에 맞게 remap 해서
 * 다음 세 축을 갖는 3x3 행렬을 만든다(PeakFinder 와 같은 규약).
 *
 *   행0 = 화면 오른쪽,  행1 = 후면 카메라가 보는 방향,  행2 = 화면 위쪽
 *
 * 이 앱이 거리 계산에 쓰는 값은 "카메라가 수평선보다 얼마나 아래를 보는가"(내림각) 하나다.
 * 지자기(나침반)는 쓰지 않는다. 그래서 기본 센서로 TYPE_GAME_ROTATION_VECTOR 를 쓴다.
 * 방위각은 절대값이 필요 없고 화면에 수평선을 그리는 데만 쓰므로 상대값으로 충분하며,
 * 오히려 철제 구조물 근처에서 나침반이 튀는 문제를 피할 수 있다.
 *
 * ── 내림각만은 중력 센서에서 직접 받는다 ──
 *
 * 회전 벡터는 자이로를 섞어 만든 값이라 손을 따라 즉각 반응하는 대신 **정지 상태의 절대
 * 정확도가 떨어진다**(수백분의 몇 도씩 치우칠 수 있다). 반면 멈춰 있는 폰의 기울기는
 * 중력 벡터만으로 0.05° 수준까지 알 수 있다. 거리는 `d = h/tanθ` 라 각도 오차가 거리
 * 오차로 증폭되므로, 내림각은 회전 행렬에서 꺼내지 않고 중력 센서에서 직접 계산한다.
 *
 *   카메라 광축 = 기기 −Z 축 → 올려본각 = asin(−a_z / |a|)
 *
 * 대신 손이 움직이는 동안에는 가속도가 섞여 값이 틀어지므로, |a| 가 중력에서 벗어난
 * 표본은 "흔들림"으로 보고 측정을 막는다.
 */
class OrientationTracker(
    context: Context,
    private val displayRotation: () -> Int
) : SensorEventListener {

    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager

    /** 지자기를 쓰지 않는 회전 벡터(자이로+가속도). 방위는 상대값이지만 훨씬 안정적이다. */
    private val gameSensor: Sensor? = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)

    /** 자이로가 없는 기기를 위한 대체 */
    private val fusedSensor: Sensor? = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    /** 내림각 전용. 중력 방향을 직접 주는 센서(없으면 가속도계) */
    private val gravitySensor: Sensor? = sm.getDefaultSensor(Sensor.TYPE_GRAVITY)
        ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    /** 자세가 갱신될 때마다 호출된다(메인 스레드) */
    var onUpdate: (() -> Unit)? = null

    /** 화면 좌표계로 remap 된 회전 행렬 */
    val matrix = FloatArray(9)

    var hasData = false
        private set

    fun available() = gameSensor != null || fusedSensor != null

    private var active: Sensor? = null

    fun start() {
        stop()
        active = gameSensor ?: fusedSensor ?: return
        // 30Hz. 0.4초 창에 12표본이면 흔들림 폭을 재기에 충분하고,
        // 그 이상은 앱 프로세서를 더 자주 깨우는 값만큼 배터리만 쓴다.
        sm.registerListener(this, active, SAMPLE_PERIOD_US)
        gravitySensor?.let { sm.registerListener(this, it, SAMPLE_PERIOD_US) }
        rotationDirty = true
    }

    fun stop() {
        if (active != null) {
            sm.unregisterListener(this)
            active = null
            samples = 0
            head = 0
            hasGravity = false
        }
    }

    /** 화면 회전이 바뀌었을 때 호출 */
    fun onDisplayRotationChanged() {
        rotationDirty = true
    }

    // ── 각도 ──

    /**
     * 카메라 광축의 올려본각(도). +면 수평선 위, -면 아래를 보고 있다.
     *
     * 중력 센서가 있으면 그 값을 쓴다(정지 상태에서 훨씬 정확하다).
     * 회전 행렬에서 꺼낸 값은 중력 센서가 없는 기기를 위한 대체다.
     */
    val elevationDeg: Double
        get() = if (hasGravity) gravityElevationDeg
        else Math.toDegrees(asin(matrix[7].toDouble().coerceIn(-1.0, 1.0)))

    /** 중력 벡터로 직접 구한 올려본각(도) */
    var gravityElevationDeg = 0.0
        private set

    /** 중력 외의 가속도가 섞여 있는가(손이 움직이는 중) */
    var accelerating = false
        private set

    private var hasGravity = false

    /** 카메라 광축의 방위각(도). 절대 북쪽이 아니라 센서를 켠 시점 기준의 상대값이다. */
    val azimuthDeg: Double
        get() = (Math.toDegrees(atan2(matrix[1].toDouble(), matrix[4].toDouble())) + 360.0) % 360.0

    /** 화면이 좌우로 기울어진 각도(도). 0이면 수평선이 화면과 나란하다. */
    val rollDeg: Double
        get() = Math.toDegrees(atan2(matrix[6].toDouble(), matrix[8].toDouble()))

    /**
     * 방향 벡터(동, 북, 상)를 화면 좌표계로 변환한다.
     * 결과: [오른쪽 성분, 카메라 정면 성분, 화면 위 성분]
     */
    fun toCameraFrame(east: Double, north: Double, up: Double, out: DoubleArray) {
        out[0] = matrix[0] * east + matrix[3] * north + matrix[6] * up
        out[1] = matrix[1] * east + matrix[4] * north + matrix[7] * up
        out[2] = matrix[2] * east + matrix[5] * north + matrix[8] * up
    }

    // ── 최근 조준각 표본 ──
    //
    // 손으로 든 폰은 늘 조금씩 떨린다. 버튼을 누른 그 순간의 각도 하나만 쓰면
    // 그 떨림이 그대로 결과에 실리므로, 최근 구간의 평균을 쓰고 그 구간에서
    // 조준점이 흔들린 폭을 오차 추정에 넣는다.

    private val bufEl = DoubleArray(SAMPLE_CAP)
    private val bufAz = DoubleArray(SAMPLE_CAP)
    private val bufAt = LongArray(SAMPLE_CAP)
    private var head = 0
    private var samples = 0

    /** 최근 구간의 조준각 평균과 흔들림 폭 */
    class Aim(val elDeg: Double, val azDeg: Double, val jitterDeg: Double, val count: Int)

    /**
     * 최근 [windowMs] 안의 표본을 평균낸다. 표본이 없으면 현재 값 하나로 답한다.
     * jitterDeg 는 그 구간에서 조준점이 흔들린 폭(상하/좌우 합성 표준편차)이다.
     */
    fun recentAim(windowMs: Long = 400L): Aim {
        if (samples == 0) return Aim(elevationDeg, azimuthDeg, 0.0, 0)
        val now = SystemClock.uptimeMillis()
        // 방위각은 0/360 을 넘나들 수 있어 가장 최근 표본을 기준으로 펴서 더한다
        val ref = bufAz[(head - 1 + SAMPLE_CAP) % SAMPLE_CAP]
        var n = 0
        var sumEl = 0.0
        var sumAz = 0.0
        for (k in 0 until samples) {
            val i = (head - 1 - k + SAMPLE_CAP * 2) % SAMPLE_CAP
            if (now - bufAt[i] > windowMs) break
            sumEl += bufEl[i]
            sumAz += unwrap(bufAz[i], ref)
            n++
        }
        if (n == 0) return Aim(elevationDeg, azimuthDeg, 0.0, 0)
        val mEl = sumEl / n
        val mAz = sumAz / n
        var acc = 0.0
        for (k in 0 until n) {
            val i = (head - 1 - k + SAMPLE_CAP * 2) % SAMPLE_CAP
            val de = bufEl[i] - mEl
            val da = unwrap(bufAz[i], ref) - mAz
            acc += de * de + da * da
        }
        val jitter = if (n < 2) 0.0 else sqrt(acc / (n - 1))
        return Aim(mEl, (mAz + 360.0) % 360.0, jitter, n)
    }

    private fun unwrap(v: Double, ref: Double): Double {
        var x = v
        while (x - ref > 180.0) x -= 360.0
        while (ref - x > 180.0) x += 360.0
        return x
    }

    // ── 센서 ──

    private val q = FloatArray(4)        // [w, x, y, z]
    private val qNew = FloatArray(4)
    private val rotVec = FloatArray(4)   // [x, y, z, w]
    private val raw = FloatArray(9)
    private val vec4 = FloatArray(4)

    private var rotationDirty = true
    private var axisX = SensorManager.AXIS_X
    private var axisY = SensorManager.AXIS_Z

    override fun onSensorChanged(event: SensorEvent) {
        val type = event.sensor.type
        if (type == Sensor.TYPE_GRAVITY || type == Sensor.TYPE_ACCELEROMETER) {
            onGravity(event)
            return
        }
        if (type != Sensor.TYPE_GAME_ROTATION_VECTOR &&
            type != Sensor.TYPE_ROTATION_VECTOR
        ) return

        // 회전 벡터의 값 개수는 기기마다 다르다(3, 4, 5개).
        // 4개 이상이면 values[3] 이 스칼라부(w)이므로 앞 4개만 넘기고,
        // 3개뿐이면 길이 3짜리 배열을 그대로 넘겨야 한다.
        // getQuaternionFromVector 가 그때만 w = sqrt(1 − |v|²) 로 복원해 주기 때문이다.
        // (길이 4 배열에 w=0 을 채워 넘기면 180° 돌아간 엉뚱한 자세가 된다)
        val values = event.values
        if (values.size >= 4) {
            System.arraycopy(values, 0, vec4, 0, 4)
            SensorManager.getQuaternionFromVector(qNew, vec4)
        } else {
            SensorManager.getQuaternionFromVector(qNew, values)
        }
        if (!hasData) {
            System.arraycopy(qNew, 0, q, 0, 4)
        } else {
            // 부호가 뒤집힌 쿼터니언은 보간 전에 맞춰준다
            var dot = 0f
            for (i in 0..3) dot += q[i] * qNew[i]
            val s = if (dot < 0) -1f else 1f
            var norm = 0f
            for (i in 0..3) {
                q[i] = q[i] * (1 - SMOOTH) + s * qNew[i] * SMOOTH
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
        hasData = true

        bufEl[head] = elevationDeg
        bufAz[head] = azimuthDeg
        bufAt[head] = SystemClock.uptimeMillis()
        head = (head + 1) % SAMPLE_CAP
        if (samples < SAMPLE_CAP) samples++

        onUpdate?.invoke()
    }

    /**
     * 중력 벡터에서 카메라 광축의 올려본각을 낸다.
     * 카메라는 기기 −Z 방향을 보므로, 그 방향과 수평면이 이루는 각은 asin(−a_z/|a|) 다.
     */
    private fun onGravity(event: SensorEvent) {
        val v = event.values
        if (v.size < 3) return
        var x = v[0].toDouble()
        var y = v[1].toDouble()
        var z = v[2].toDouble()
        if (event.sensor.type == Sensor.TYPE_ACCELEROMETER) {
            // 가속도계에는 손떨림이 섞여 있어 천천히 따라가게 한다
            val a = if (hasGravity) 0.15 else 1.0
            gx += (x - gx) * a
            gy += (y - gy) * a
            gz += (z - gz) * a
            x = gx; y = gy; z = gz
        }
        val norm = sqrt(x * x + y * y + z * z)
        if (norm < 1.0) return
        gravityElevationDeg = Math.toDegrees(asin((-z / norm).coerceIn(-1.0, 1.0)))
        accelerating = abs(norm - 9.80665) > ACCEL_LIMIT
        hasGravity = true
    }

    private var gx = 0.0
    private var gy = 0.0
    private var gz = 0.0

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    companion object {
        /** 0에 가까울수록 부드럽고 느리게, 1에 가까울수록 즉각 반응 */
        private const val SMOOTH = 0.25f

        /** 자세 표본 주기(us) */
        private const val SAMPLE_PERIOD_US = 33_000

        /** 30Hz 기준 약 1초치 */
        private const val SAMPLE_CAP = 32

        /** 이 이상 흔들리면 화면에 흔들림 경고를 띄운다 */
        const val STEADY_LIMIT_DEG = 0.35

        /** |a| 가 중력에서 이만큼(m/s²) 벗어나면 손이 움직이는 중으로 본다 */
        const val ACCEL_LIMIT = 0.25

        /** 두 방위각의 차이(-180..180) */
        fun azimuthDiff(a: Double, b: Double): Double {
            var d = (a - b) % 360.0
            if (d > 180.0) d -= 360.0
            if (d < -180.0) d += 360.0
            return d
        }
    }
}
