package com.example.peakfinder

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.view.Surface
import kotlin.math.atan2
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

    fun available() = fusedSensor != null || lowPowerSensor != null

    private var active: Sensor? = null

    /**
     * @param powerSaving true 면 저전력 센서 + 10Hz, false 면 기본 센서 + 30Hz
     */
    fun start(powerSaving: Boolean) {
        stop()
        val sensor = if (powerSaving) (lowPowerSensor ?: fusedSensor)
        else (fusedSensor ?: lowPowerSensor)
        active = sensor ?: return
        // 샘플링 주기를 직접 주면 SENSOR_DELAY_GAME(20ms)보다 훨씬 적게 깨운다
        val periodUs = if (powerSaving) 100_000 else 33_000
        sm.registerListener(this, sensor, periodUs)
        rotationDirty = true
    }

    fun stop() {
        if (active != null) {
            sm.unregisterListener(this)
            active = null
        }
    }

    /** 화면 회전이 바뀌었을 때 호출 (매 이벤트마다 회전값을 조회하지 않기 위한 캐시) */
    fun onDisplayRotationChanged() {
        rotationDirty = true
    }

    // ── 쿼터니언 저역 필터 (라벨 떨림 방지) ──
    private val q = FloatArray(4)        // [w, x, y, z]
    private val qNew = FloatArray(4)
    private val rotVec = FloatArray(4)   // [x, y, z, w]
    private val raw = FloatArray(9)

    private var rotationDirty = true
    private var axisX = SensorManager.AXIS_X
    private var axisY = SensorManager.AXIS_Z

    override fun onSensorChanged(event: SensorEvent) {
        val type = event.sensor.type
        if (type != Sensor.TYPE_ROTATION_VECTOR &&
            type != Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR
        ) return

        SensorManager.getQuaternionFromVector(qNew, event.values)
        if (!hasData) {
            System.arraycopy(qNew, 0, q, 0, 4)
        } else {
            // 부호가 뒤집힌 쿼터니언은 보간 전에 맞춰준다
            var dot = 0f
            for (i in 0..3) dot += q[i] * qNew[i]
            val s = if (dot < 0) -1f else 1f
            val a = SMOOTH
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
        hasData = true
        onUpdate?.invoke()
    }

    override fun onAccuracyChanged(sensor: Sensor?, acc: Int) {
        if (sensor?.type == Sensor.TYPE_ROTATION_VECTOR ||
            sensor?.type == Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR
        ) accuracy = acc
    }

    /** 나침반 보정이 필요한 상태인지 */
    fun needsCalibration() =
        accuracy == SensorManager.SENSOR_STATUS_UNRELIABLE ||
                accuracy == SensorManager.SENSOR_STATUS_ACCURACY_LOW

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
        /** 0에 가까울수록 부드럽고 느리게, 1에 가까울수록 즉각 반응 */
        const val SMOOTH = 0.18f
    }
}
