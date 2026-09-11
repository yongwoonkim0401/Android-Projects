package com.example.camruler

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * 그린 경사 측정.
 *
 * 폰을 화면이 하늘을 보게 그린 위에 내려놓고, **폰의 윗변이 홀을 향하게** 두면
 * 중력 벡터가 곧바로 그 자리의 경사를 알려 준다. 카메라도 각도 계산도 필요 없고,
 * 중력은 흔들리지 않으므로 이 앱에서 가장 정확한 측정이다(0.1% 수준).
 *
 * 폰이 수평면에 놓이면 중력 센서는 (0, 0, +9.8) 을 준다. 면이 기울면 그만큼 기울어진
 * 값이 나오므로, 화면 기준 기울기는 다음과 같다.
 *
 *   진행 방향 경사(오르막 +) = −ay / az        (폰 윗변 = 홀 방향)
 *   좌우 경사(오른쪽 높음 +) = −ax / az
 *
 * ── 기기 바이어스 ──
 *
 * 갤럭시 S23 울트라처럼 카메라가 튀어나온 폰은 바닥에 그냥 놓으면 렌즈에 걸려 기울어진다.
 * 그 기울기는 1° 만 되어도 1.7% 라 그린 읽기에서는 치명적이다. 그래서 [Bias] 를 빼 준다.
 * 바이어스는 "아무 평평한 곳에 놓고 재고 → 제자리에서 180° 돌려 다시 재기" 로 구한다.
 * 폰을 돌리면 면의 경사는 폰 기준으로 부호가 뒤집히지만 기기 자신의 기울기는 그대로이므로,
 * 두 측정의 **평균이 기기 바이어스**, 차이의 절반이 진짜 경사다. 수평인 바닥을 따로 찾을
 * 필요가 없다는 점이 이 방법의 장점이다.
 */
class GreenSlope(context: Context) : SensorEventListener {

    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager

    /** 중력만 뽑아 주는 센서. 없으면 가속도계를 저역 필터로 대신 쓴다. */
    private val gravity: Sensor? = sm.getDefaultSensor(Sensor.TYPE_GRAVITY)
    private val accel: Sensor? = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    var onUpdate: (() -> Unit)? = null

    /** 화면 기준 중력 성분 */
    private var gx = 0.0
    private var gy = 0.0
    private var gz = 9.8

    var hasData = false
        private set

    /** 기기 자체의 기울기(경사값으로 저장) */
    class Bias(val x: Double, val y: Double)

    var bias = Bias(0.0, 0.0)

    private var active: Sensor? = null

    fun available() = gravity != null || accel != null

    fun start() {
        stop()
        active = gravity ?: accel ?: return
        // 정지한 폰의 기울기라 빠른 표본이 필요 없다(20Hz)
        sm.registerListener(this, active, 50_000)
    }

    fun stop() {
        if (active != null) {
            sm.unregisterListener(this)
            active = null
            samples = 0
            head = 0
            hasData = false
        }
    }

    /** 한 번의 경사 읽기 */
    class Reading(
        /** 홀 쪽이 높으면 + (오르막) */
        val alongGrade: Double,
        /** 오른쪽이 높으면 + (공은 왼쪽으로 흐른다) */
        val crossGrade: Double
    ) {
        val totalGrade: Double get() = hypot(alongGrade, crossGrade)
        val tiltDeg: Double get() = Math.toDegrees(Math.atan(totalGrade))
    }

    /** 바이어스를 뺀 지금 값 */
    fun reading(): Reading {
        if (!hasData || abs(gz) < 1.0) return Reading(0.0, 0.0)
        return Reading(-gy / gz - bias.y, -gx / gz - bias.x)
    }

    /** 바이어스를 빼지 않은 원본. 0점 잡기에 쓴다. */
    fun rawReading(): Reading {
        if (!hasData || abs(gz) < 1.0) return Reading(0.0, 0.0)
        return Reading(-gy / gz, -gx / gz)
    }

    /**
     * 최근 1초 표본의 평균. 화면 버튼을 누르는 순간 폰이 살짝 흔들려도 값이 흔들리지 않는다.
     * @param raw true 면 기기 바이어스를 빼지 않는다(0점 잡기용)
     */
    fun averageReading(raw: Boolean = false): Reading {
        if (samples < CAP) return if (raw) rawReading() else reading()
        var mx = 0.0
        var my = 0.0
        for (i in 0 until CAP) {
            mx += bufX[i]; my += bufY[i]
        }
        mx /= CAP; my /= CAP
        return if (raw) Reading(my, mx) else Reading(my - bias.y, mx - bias.x)
    }

    /** 폰이 화면을 위로 하고 거의 눕혀져 있는가 */
    fun laidFlat(): Boolean = hasData && gz > 9.0 && hypot(gx, gy) < 2.5

    // ── 안정도 ──
    //
    // 손에 든 채로 재면 값이 의미 없으므로, 최근 표본이 충분히 잔잔할 때만 측정을 받는다.

    private val bufX = DoubleArray(CAP)
    private val bufY = DoubleArray(CAP)
    private var head = 0
    private var samples = 0

    /** 최근 표본의 흔들림 폭(경사 단위). 이 값이 작아야 믿을 수 있다. */
    fun jitter(): Double {
        if (samples < CAP) return Double.MAX_VALUE
        var mx = 0.0
        var my = 0.0
        for (i in 0 until CAP) {
            mx += bufX[i]; my += bufY[i]
        }
        mx /= CAP; my /= CAP
        var acc = 0.0
        for (i in 0 until CAP) {
            val dx = bufX[i] - mx
            val dy = bufY[i] - my
            acc += dx * dx + dy * dy
        }
        return sqrt(acc / (CAP - 1))
    }

    fun steady(): Boolean = jitter() < STEADY_LIMIT

    override fun onSensorChanged(event: SensorEvent) {
        val v = event.values
        if (v.size < 3) return
        if (event.sensor.type == Sensor.TYPE_GRAVITY) {
            gx = v[0].toDouble(); gy = v[1].toDouble(); gz = v[2].toDouble()
        } else {
            // 가속도계에는 손떨림·진동이 섞여 있어 천천히 따라가게 한다
            val a = if (hasData) 0.12 else 1.0
            gx += (v[0] - gx) * a
            gy += (v[1] - gy) * a
            gz += (v[2] - gz) * a
        }
        hasData = true
        if (abs(gz) > 1.0) {
            bufX[head] = -gx / gz
            bufY[head] = -gy / gz
            head = (head + 1) % CAP
            if (samples < CAP) samples++
        }
        onUpdate?.invoke()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private companion object {
        /** 20Hz 기준 약 1초치 */
        const val CAP = 20

        /** 이 이상 흔들리면 측정을 막는다(경사 0.2%) */
        const val STEADY_LIMIT = 0.002
    }
}
