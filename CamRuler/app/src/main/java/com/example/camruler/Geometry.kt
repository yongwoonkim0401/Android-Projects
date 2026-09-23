package com.example.camruler

import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * 공에서 홀까지의 거리 측정.
 *
 * 거리 센서(ToF/LiDAR)는 쓰지 않는다. 갤럭시 S23 울트라를 포함해 요즘 폰에는 후면 ToF 가
 * 없기 때문이다. 대신 폰이 확실하게 알 수 있는 두 가지로 삼각형을 닫는다.
 *
 *   1) 카메라 렌즈가 지면에서 떨어진 높이 h  (사용자가 알려주는 유일한 길이 기준자)
 *   2) 조준선이 수평선보다 얼마나 아래를 보는지의 각 θ  (중력 방향이라 정확하다)
 *
 *      카메라 ─────────── 수평선
 *        |＼ θ
 *      h |  ＼
 *        |    ＼
 *      ──┴──────＼────  그린
 *        <-- d -->
 *
 *   평지라면  d = h / tan θ
 *
 * ── 그린 경사를 반영한 보정 ──
 *
 * 그린은 평평하지 않다. 공이 있는 자리를 원점으로 두고 홀 쪽으로 기울기 s 로 오르내린다고 보면
 * 조준선은 `h − x·tan θ = s·x` 인 지점에서 그린과 만나므로
 *
 *   d = h / (tan θ + s)
 *
 * 경사 s 는 폰을 그린에 눕혀 이미 재 두었다([GreenSlope]). 8 m 퍼팅에서 2% 오르막이면
 * 이 보정만으로 거리가 10% 넘게 달라지기 때문에, 경사를 먼저 재고 거리를 재는 순서로 쓴다.
 */
object Geometry {

    /**
     * 자세 센서 자체의 각도 잡음(도). 손 흔들림 폭과 합쳐서 쓴다.
     * 내림각을 중력 벡터에서 직접 받으므로(회전 벡터 융합값이 아니라) 이 값이 작다.
     */
    const val SENSOR_SIGMA_DEG = 0.10

    /** 카메라 높이를 사용자가 재면서 생기는 오차(m) */
    const val HEIGHT_SIGMA_M = 0.02

    /** 그린 경사 측정의 오차(기울기). 중력 기준이라 작다. */
    const val GRADE_SIGMA = 0.003

    /** 이보다 수평에 가깝게 조준하면 거리가 발산한다 */
    const val MIN_DEPRESSION_DEG = 0.6

    /** 이 거리를 넘으면 값을 믿지 말라고 알린다 (퍼팅에는 한참 넘는 값이다) */
    const val FAR_LIMIT_M = 60.0

    /**
     * @param distanceM   조준한 지점까지의 수평 거리
     * @param warning     결과를 그대로 믿기 어려울 때의 사유
     */
    class Result(
        val distanceM: Double,
        val distErrM: Double,
        val warning: String? = null
    )

    /**
     * 조준한 지점까지의 수평 거리.
     *
     * @param cameraH       카메라 높이(m)
     * @param depressionDeg 내림각(도). 아래를 볼수록 크다.
     * @param alongGrade    조준 방향의 그린 경사(오르막 +). 모르면 0.
     * @param sigmaDeg      이번 조준의 각도 오차(도)
     */
    fun distanceOnSlope(
        cameraH: Double, depressionDeg: Double, alongGrade: Double, sigmaDeg: Double
    ): Result? {
        if (depressionDeg < MIN_DEPRESSION_DEG) return null
        val x = doubleArrayOf(Math.toRadians(depressionDeg), cameraH, alongGrade)
        val s = doubleArrayOf(Math.toRadians(sigmaDeg), HEIGHT_SIGMA_M, GRADE_SIGMA)
        val f = { v: DoubleArray -> v[1] / (tan(v[0]) + v[2]) }
        val d = f(x)
        if (!d.isFinite() || d <= 0) return null
        val err = uncertainty(x, s, f)
        val warn = when {
            d > FAR_LIMIT_M -> "너무 멀어서 각도 한 번으로는 신뢰하기 어렵습니다"
            depressionDeg < 2.0 -> "조준각이 낮습니다. 폰을 눈높이로 들고 홀 바닥을 조준하세요"
            else -> null
        }
        return Result(d, err, warn)
    }

    /**
     * 거리를 아는 지면 지점 **두 곳**을 조준한 결과로 카메라 높이와 수평 0점을 함께 구한다.
     *
     * 한 점만 쓰면 `h = d·tanθ` 로 높이는 나오지만, 조준각이 δ 만큼 치우쳐 있으면
     * 그 치우침이 높이 안으로 흡수된다. 보정한 그 거리에서는 맞고 다른 거리에서는 틀어지는 이유다.
     * 거리가 다른 두 점을 쓰면 미지수 둘(h, δ)에 식이 둘이라 치우침 자체를 분리해 낼 수 있다.
     *
     *   d1·tan(−e1 − δ) = h = d2·tan(−e2 − δ)
     *
     * 왼쪽에서 오른쪽을 뺀 함수는 δ 에 대해 단조증가라 이분법으로 안전하게 풀린다.
     * 먼 점이 멀수록 δ 가 잘 결정된다(2m/10m 조합이 2m/6m 보다 낫다).
     *
     * @param eNearDeg/[eFarDeg] 센서 원본 올려본각(도). 보정 전 값이어야 한다.
     * @return [높이(m), 수평 0점(도)] 또는 풀 수 없으면 null
     */
    fun solveTwoPoint(
        dNear: Double, eNearDeg: Double,
        dFar: Double, eFarDeg: Double
    ): DoubleArray? {
        if (dFar <= dNear * 1.2) return null          // 두 거리가 충분히 달라야 한다

        fun heightAt(deltaDeg: Double, d: Double, eDeg: Double): Double {
            val th = Math.toRadians(-(eDeg + deltaDeg))
            if (th < MIN_CALIB_RAD || th > MAX_CALIB_RAD) return Double.NaN
            return d * tan(th)
        }

        fun gap(deltaDeg: Double): Double {
            val a = heightAt(deltaDeg, dNear, eNearDeg)
            val b = heightAt(deltaDeg, dFar, eFarDeg)
            return if (a.isNaN() || b.isNaN()) Double.NaN else a - b
        }

        var lo = -MAX_TILT_DEG
        var hi = MAX_TILT_DEG
        val gLo = gap(lo)
        val gHi = gap(hi)
        // 부호가 갈리지 않으면 두 조준이 서로 맞지 않는 것이다(다른 높이의 지점을 봤거나 거리가 틀렸거나)
        if (gLo.isNaN() || gHi.isNaN() || gLo > 0.0 || gHi < 0.0) return null
        repeat(60) {
            val mid = (lo + hi) / 2
            if (gap(mid) < 0.0) lo = mid else hi = mid
        }
        val delta = (lo + hi) / 2
        val h = heightAt(delta, dNear, eNearDeg)
        if (!h.isFinite() || h < 0.15 || h > 3.0) return null
        return doubleArrayOf(h, delta)
    }

    /** 보정에서 허용하는 수평 0점의 범위(도) */
    const val MAX_TILT_DEG = 12.0

    private val MIN_CALIB_RAD = Math.toRadians(0.2)
    private val MAX_CALIB_RAD = Math.toRadians(80.0)

    /**
     * 오차 전파. 각 입력을 자기 표준편차만큼 흔들어 결과가 얼마나 움직이는지 보고
     * 제곱합의 제곱근을 취한다(수치 미분 방식). 식이 바뀌어도 따로 손볼 곳이 없다.
     */
    fun uncertainty(x: DoubleArray, sigma: DoubleArray, f: (DoubleArray) -> Double): Double {
        val work = DoubleArray(x.size)
        var acc = 0.0
        for (i in x.indices) {
            val s = sigma[i]
            if (s <= 0.0) continue
            System.arraycopy(x, 0, work, 0, x.size)
            work[i] = x[i] + s
            val hi = f(work)
            work[i] = x[i] - s
            val lo = f(work)
            if (!hi.isFinite() || !lo.isFinite()) return Double.NaN
            val half = (hi - lo) / 2.0
            acc += half * half
        }
        return sqrt(acc)
    }

    /** 이번 조준에 쓸 각도 오차(도): 센서 잡음과 손 흔들림 폭의 합성 */
    fun aimSigmaDeg(jitterDeg: Double): Double =
        sqrt(SENSOR_SIGMA_DEG * SENSOR_SIGMA_DEG + jitterDeg * jitterDeg)

    /** 길이 표기. 값의 크기에 따라 자릿수를 줄인다. */
    fun fmtM(v: Double): String {
        val a = abs(v)
        return when {
            !v.isFinite() -> "—"
            a < 10.0 -> String.format("%.2f m", v)
            a < 100.0 -> String.format("%.1f m", v)
            else -> String.format("%.0f m", v)
        }
    }

    /** 부호를 살린 길이 표기(높낮이용) */
    fun fmtSigned(v: Double): String {
        val s = fmtM(abs(v))
        return if (v >= 0) "+$s" else "-$s"
    }

    /** 오차 표기(± 뒤에 붙는 값) */
    fun fmtErr(v: Double): String = when {
        !v.isFinite() -> "?"
        v < 10.0 -> String.format("%.2f", v)
        v < 100.0 -> String.format("%.1f", v)
        else -> String.format("%.0f", v)
    }
}
