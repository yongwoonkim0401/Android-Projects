package com.example.camruler

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * 퍼팅 라인 계산.
 *
 * 그린을 공과 홀 사이에서 하나의 평면으로 보고, 그 위를 구르는 공의 운동을 직접 적분한다.
 * 표를 외워 쓰는 대신 실제 운동방정식을 푸는 쪽이 오르막·내리막·그린 빠르기가 섞였을 때도 맞는다.
 *
 * ── 운동방정식 ──
 *
 *   dv/dt = −A·v̂ + a_g
 *
 *   A    : 구름 저항에 의한 감속도. 스팀프 지수에서 바로 나온다.
 *          스팀프미터는 공을 1.83 m/s 로 굴려 평지에서 굴러간 거리 S 를 재는 도구이므로
 *          A = 1.83² / (2S) 다. (스팀프 9피트 → 0.61 m/s², 12피트 → 0.46 m/s²)
 *   a_g  : 경사가 공을 끌어내리는 가속도. 구르는 구는 위치에너지의 5/7 만 병진운동에
 *          쓰므로 a_g = (5/7)·g·경사 다.
 *
 * ── 푸는 방법 ──
 *
 * 원하는 것은 "홀에 알맞은 세기로 굴러 들어가는 궤적"이다. 앞에서부터 발사각과 세기를
 * 같이 맞추려면 2차원 탐색이 되지만, **홀에서 거꾸로 굴리면** 1차원으로 줄어든다.
 * 홀에 들어갈 때의 속도 크기는 "홀을 지나쳤다면 몇 cm 더 굴렀을까"(margin)로 정해지므로,
 * 남는 자유도는 들어오는 방향 하나뿐이다. 그 방향을 이분법으로 훑어 거꾸로 굴린 궤적이
 * 공 위치를 지나게 만들면, 그 지점의 속도가 그대로 "쳐야 할 방향과 세기"가 된다.
 *
 * 좌표계: x = 공에서 홀로 가는 방향, y = 그 오른쪽. 공이 원점, 홀이 (L, 0).
 * 경사는 기울기(rise/run)로 받는다. alongGrade > 0 이면 홀 쪽이 높은 오르막,
 * crossGrade > 0 이면 오른쪽이 높아 공이 왼쪽으로 흘러간다.
 */
object Putt {

    /**
     * 공에서 홀까지의 경사 분포.
     *
     * 그린은 한 장의 평면이 아니다. 공 옆은 평평한데 홀 근처만 흘러내리는 경우가 흔하다.
     * 그래서 여러 지점에서 잰 경사를 **공(0) ~ 홀(1) 사이의 위치**에 놓고 그 사이를 직선으로
     * 잇는다. 적분할 때 공이 지금 있는 자리의 경사를 그때그때 꺼내 쓴다.
     *
     * 잰 지점이 하나뿐이면 예전처럼 전 구간 같은 경사로 본다.
     */
    class SlopeProfile private constructor(
        private val ts: DoubleArray,
        private val alongs: DoubleArray,
        private val crosses: DoubleArray
    ) {
        class Sample(val at: Double, val alongGrade: Double, val crossGrade: Double)

        val count: Int get() = ts.size

        /** 위치 [t](0=공, 1=홀)에서의 오르막 경사 */
        fun alongAt(t: Double): Double = interp(t, alongs)

        /** 위치 [t] 에서의 좌우 경사 */
        fun crossAt(t: Double): Double = interp(t, crosses)

        /** 구간 평균. 오르내림은 총 높이차만 문제라 평균이면 충분하다. */
        val meanAlong: Double = mean(alongs)
        val meanCross: Double = mean(crosses)

        /** 좌우 경사가 구간마다 얼마나 다른가(이중 브레이크 판단용) */
        val crossSpread: Double =
            if (crosses.size < 2) 0.0 else (crosses.max() - crosses.min())

        private fun interp(t: Double, v: DoubleArray): Double {
            if (ts.size == 1) return v[0]
            if (t <= ts[0]) return v[0]
            if (t >= ts[ts.size - 1]) return v[v.size - 1]
            for (i in 1 until ts.size) {
                if (t <= ts[i]) {
                    val f = (t - ts[i - 1]) / (ts[i] - ts[i - 1])
                    return v[i - 1] + (v[i] - v[i - 1]) * f
                }
            }
            return v[v.size - 1]
        }

        private fun mean(v: DoubleArray): Double {
            if (ts.size == 1) return v[0]
            var s = 0.0
            for (i in 0..MEAN_STEPS) s += interp(i.toDouble() / MEAN_STEPS, v)
            return s / (MEAN_STEPS + 1)
        }

        companion object {
            private const val MEAN_STEPS = 64

            val FLAT = SlopeProfile(
                doubleArrayOf(0.0), doubleArrayOf(0.0), doubleArrayOf(0.0)
            )

            fun of(samples: List<Sample>): SlopeProfile {
                if (samples.isEmpty()) return FLAT
                val sorted = samples.sortedBy { it.at }
                return SlopeProfile(
                    DoubleArray(sorted.size) { sorted[it].at },
                    DoubleArray(sorted.size) { sorted[it].alongGrade },
                    DoubleArray(sorted.size) { sorted[it].crossGrade }
                )
            }
        }
    }

    private const val G = 9.80665

    /** 스팀프미터가 공을 내보내는 속도(m/s) */
    private const val STIMP_LAUNCH = 1.83

    /** 구르는 구가 병진운동에 쓰는 위치에너지 비율 */
    private const val ROLL = 5.0 / 7.0

    private const val DT = 0.002
    private const val MAX_STEPS = 6000

    /** 스팀프 지수(피트) → 평지 감속도(m/s²) */
    fun deceleration(stimpFeet: Double): Double {
        val s = (stimpFeet * 0.3048).coerceAtLeast(0.5)
        return STIMP_LAUNCH * STIMP_LAUNCH / (2 * s)
    }

    class Advice(
        val lengthM: Double,
        val profile: SlopeProfile,
        /** 홀에서 얼마나 옆을 겨냥해야 하는가(m). + 오른쪽 */
        val aimOffsetM: Double,
        /** 공에서 본 조준 방향(도). + 오른쪽 */
        val aimAngleDeg: Double,
        /** 쳐야 할 초기 속도(m/s) */
        val launchSpeed: Double,
        /** 같은 세기로 평지에서 굴렸을 때의 거리(m). "얼마나 세게"를 이 숫자로 읽는다 */
        val flatEquivalentM: Double,
        /** 홀이 공보다 높은 정도(m). − 면 내리막 */
        val riseM: Double,
        /** 그림용 궤적 (x, y) 쌍 */
        val path: FloatArray,
        val warning: String?
    ) {
        val aimRight: Boolean get() = aimOffsetM >= 0
        val meanAlong: Double get() = profile.meanAlong
        val meanCross: Double get() = profile.meanCross
    }

    /**
     * @param lengthM   공~홀 수평 거리
     * @param marginM   홀이 없었다면 지나쳐 굴렀을 거리(세기 기준). 보통 0.3~0.5 m
     */
    fun solve(
        lengthM: Double,
        profile: SlopeProfile,
        stimpFeet: Double,
        marginM: Double
    ): Advice? {
        if (lengthM < 0.2 || lengthM > 60.0) return null
        val a = deceleration(stimpFeet)
        val vHole = sqrt(2 * a * marginM.coerceIn(0.05, 2.0))

        // 내리막이 너무 급하면 공이 스스로 멈추지 못한다(홀 근처 경사로 본다)
        val slopePull = ROLL * G * hypot(profile.alongAt(1.0), profile.crossAt(1.0))
        val unstoppable = slopePull >= a

        var lo = -70.0
        var hi = 70.0
        var missLo = backRoll(lengthM, profile, a, vHole, lo)?.miss
        val missHi = backRoll(lengthM, profile, a, vHole, hi)?.miss
        if (missLo == null || missHi == null || missLo * missHi > 0) return null
        repeat(46) {
            val mid = (lo + hi) / 2
            val m = backRoll(lengthM, profile, a, vHole, mid)?.miss ?: return null
            if (m * missLo!! > 0) {
                lo = mid; missLo = m
            } else hi = mid
        }
        val shot = backRoll(lengthM, profile, a, vHole, (lo + hi) / 2) ?: return null
        if (!shot.hit) return null

        val flatEq = shot.speed * shot.speed / (2 * a)
        val warning = when {
            unstoppable -> "이 경사에서는 공이 홀 근처에서 멈추지 않습니다. 아래쪽으로 크게 돌려 치세요"
            abs(shot.aimDeg) > 30.0 -> "휘어짐이 매우 큽니다. 경사와 거리를 다시 확인하세요"
            profile.crossSpread > 0.015 ->
                "구간마다 좌우 경사가 많이 다릅니다(이중 브레이크). 그림의 곡선을 보고 치세요"
            else -> null
        }
        return Advice(
            lengthM = lengthM,
            profile = profile,
            aimOffsetM = lengthM * tan(Math.toRadians(shot.aimDeg)),
            aimAngleDeg = shot.aimDeg,
            launchSpeed = shot.speed,
            flatEquivalentM = flatEq,
            riseM = lengthM * profile.meanAlong,
            path = forwardPath(lengthM, profile, a, shot.speed, shot.aimDeg),
            warning = warning
        )
    }

    private class Shot(val miss: Double, val speed: Double, val aimDeg: Double, val hit: Boolean)

    /**
     * 홀에서 [arrivalDeg] 방향으로 들어왔다고 보고 시간을 거꾸로 돌려 굴린다.
     * 시간을 뒤집으면 마찰이 진행 방향으로 가속하는 항이 되어(du/dτ = A·û + a_g) 공은 점점 빨라진다.
     *
     * @return 공 위치가 그 궤적의 어느 쪽으로 얼마나 벗어나 있는지(miss)와,
     *         궤적이 공에 가장 가까웠던 지점의 속도·방향
     */
    private fun backRoll(
        length: Double, profile: SlopeProfile,
        a: Double, vHole: Double, arrivalDeg: Double
    ): Shot? {
        val psi = Math.toRadians(arrivalDeg)
        var px = length
        var py = 0.0
        var ux = -vHole * cos(psi)
        var uy = -vHole * sin(psi)

        var best = Double.MAX_VALUE
        var bux = 0.0
        var buy = 0.0
        var bpx = 0.0
        var bpy = 0.0
        var travelled = 0.0
        val limit = 3 * length + 4

        for (i in 0 until MAX_STEPS) {
            val sp = hypot(ux, uy)
            if (sp < 1e-6 || sp > 15.0) break
            // 지금 있는 자리의 경사를 꺼내 쓴다
            val t = (px / length).coerceIn(0.0, 1.0)
            val agx = -ROLL * G * profile.alongAt(t)
            val agy = -ROLL * G * profile.crossAt(t)
            ux += (a * ux / sp + agx) * DT
            uy += (a * uy / sp + agy) * DT
            px += ux * DT
            py += uy * DT
            travelled += hypot(ux, uy) * DT
            val d = hypot(px, py)
            if (d < best) {
                best = d; bux = ux; buy = uy; bpx = px; bpy = py
            }
            if (travelled > limit) break
        }
        val n = hypot(bux, buy)
        if (n < 1e-9) return null
        // 진행 방향 기준으로 공이 왼쪽인지 오른쪽인지 (외적의 부호)
        val miss = (bux / n) * (0.0 - bpy) - (buy / n) * (0.0 - bpx)
        val aimDeg = Math.toDegrees(atan2(-buy, -bux))
        return Shot(miss, n, aimDeg, best < 0.5)
    }

    /** 찾은 해로 정방향으로 굴려 그림용 궤적을 만든다 */
    private fun forwardPath(
        length: Double, profile: SlopeProfile,
        a: Double, speed: Double, aimDeg: Double
    ): FloatArray {
        val th = Math.toRadians(aimDeg)
        var vx = speed * cos(th)
        var vy = speed * sin(th)
        var px = 0.0
        var py = 0.0
        val out = ArrayList<Float>(256)
        out.add(0f); out.add(0f)
        for (i in 0 until MAX_STEPS) {
            val sp = hypot(vx, vy)
            if (sp < 0.02) break
            val t = (px / length).coerceIn(0.0, 1.0)
            val agx = -ROLL * G * profile.alongAt(t)
            val agy = -ROLL * G * profile.crossAt(t)
            vx += (-a * vx / sp + agx) * DT
            vy += (-a * vy / sp + agy) * DT
            px += vx * DT
            py += vy * DT
            if (i % 10 == 0) {
                out.add(px.toFloat()); out.add(py.toFloat())
            }
            // 홀에 닿으면 거기서 끝낸다
            if (hypot(px - length, py) < 0.05) break
            if (px > length * 1.4 + 1.0) break
        }
        out.add(px.toFloat()); out.add(py.toFloat())
        return FloatArray(out.size) { out[it] }
    }

    /** 경사를 "몇 시 방향으로 몇 %" 로 읽어 주기 위한 값 */
    fun fallLineClock(alongGrade: Double, crossGrade: Double): Int {
        // 내리막 방향 = 경사가 낮아지는 쪽. 홀 방향(진행 +x)을 12시로 본다.
        val deg = Math.toDegrees(atan2(-crossGrade, -alongGrade))
        val clock = Math.round(deg / 30.0).toInt()
        return ((clock % 12) + 12) % 12
    }
}
