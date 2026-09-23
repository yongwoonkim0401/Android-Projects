package com.example.peakfinder

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan

/**
 * 태양 위치 계산 (NOAA 태양 위치 알고리즘).
 *
 * 방위를 "정확히" 맞추는 데 쓴다. 지자기 센서와 달리 태양 방위는 시각·위치만 있으면
 * 0.1도 수준으로 계산되고, 주변 금속·자석의 영향을 전혀 받지 않는다.
 * 사용자가 화면에서 태양이 보이는 지점을 한 번 눌러 주면 그 방향을 기준으로 보정값을 구한다.
 *
 * 검증(서울 37.5665, 126.9780):
 *   2026-06-21 12:30 KST → 고도 75.9도 (하지 남중고도와 일치)
 *   2026-12-21 12:30 KST → 고도 29.0도 (동지 남중고도와 일치)
 *   2026-09-11 18:00 KST → 방위 269.2도, 고도 8.5도 (일몰 약 50분 전)
 */
object SolarPosition {

    /** 진북 기준 방위각(도)과 대기 굴절을 보정한 고도(도) */
    class Result(val azimuthDeg: Double, val elevationDeg: Double) {
        /** 지평선 위로 충분히 떠 있어 화면에서 찾을 수 있는지 */
        val usable: Boolean
            get() = elevationDeg > 3.0
    }

    fun compute(lat: Double, lon: Double, timeMillis: Long): Result {
        val jd = timeMillis / 86400000.0 + 2440587.5
        val t = (jd - 2451545.0) / 36525.0

        val l0 = norm360(280.46646 + t * (36000.76983 + 0.0003032 * t))     // 평균 황경
        val m = 357.52911 + t * (35999.05029 - 0.0001537 * t)               // 평균 근점이각
        val ecc = 0.016708634 - t * (0.000042037 + 0.0000001267 * t)        // 이심률
        val mRad = Math.toRadians(m)

        // 중심차
        val c = sin(mRad) * (1.914602 - t * (0.004817 + 0.000014 * t)) +
                sin(2 * mRad) * (0.019993 - 0.000101 * t) +
                sin(3 * mRad) * 0.000289

        val omega = 125.04 - 1934.136 * t
        val lambda = (l0 + c) - 0.00569 - 0.00478 * sin(Math.toRadians(omega))   // 겉보기 황경
        val eps0 = 23.0 + (26.0 + (21.448 - t * (46.815 + t * (0.00059 - t * 0.001813))) / 60.0) / 60.0
        val eps = eps0 + 0.00256 * cos(Math.toRadians(omega))                    // 황도 경사
        val decl = asin(sin(Math.toRadians(eps)) * sin(Math.toRadians(lambda)))  // 적위(rad)

        // 균시차(분)
        val y = tan(Math.toRadians(eps / 2)).let { it * it }
        val l0r = Math.toRadians(l0)
        val eqTime = 4 * Math.toDegrees(
            y * sin(2 * l0r) - 2 * ecc * sin(mRad) + 4 * ecc * y * sin(mRad) * cos(2 * l0r) -
                    0.5 * y * y * sin(4 * l0r) - 1.25 * ecc * ecc * sin(2 * mRad)
        )

        // UTC 기준 하루 중 분 → 진태양시 → 시간각
        val minutesUtc = (timeMillis % 86_400_000L) / 60000.0
        var trueSolarTime = (minutesUtc + eqTime + 4.0 * lon) % 1440.0
        if (trueSolarTime < 0) trueSolarTime += 1440.0
        var hourAngle = trueSolarTime / 4.0 - 180.0
        if (hourAngle < -180) hourAngle += 360.0

        val latR = Math.toRadians(lat)
        val haR = Math.toRadians(hourAngle)
        val cosZenith = (sin(latR) * sin(decl) + cos(latR) * cos(decl) * cos(haR))
            .coerceIn(-1.0, 1.0)
        val zenith = acos(cosZenith)
        val elevation = 90.0 - Math.toDegrees(zenith)

        val denom = cos(latR) * sin(zenith)
        val azimuth = if (abs(denom) > 1e-9) {
            val cosAz = ((sin(latR) * cosZenith - sin(decl)) / denom).coerceIn(-1.0, 1.0)
            val az = Math.toDegrees(acos(cosAz))
            if (hourAngle > 0) norm360(az + 180.0) else norm360(540.0 - az)
        } else {
            if (lat > 0) 180.0 else 0.0
        }

        return Result(azimuth, elevation + refractionDeg(elevation))
    }

    /** 대기 굴절 보정(도) — 지평선 근처에서 태양이 실제보다 높이 보이는 만큼 */
    private fun refractionDeg(elevationDeg: Double): Double {
        if (elevationDeg > 85.0) return 0.0
        val te = tan(Math.toRadians(elevationDeg))
        val arcsec = when {
            elevationDeg > 5.0 ->
                58.1 / te - 0.07 / (te * te * te) + 0.000086 / (te * te * te * te * te)
            elevationDeg > -0.575 ->
                1735.0 + elevationDeg * (-518.2 + elevationDeg *
                        (103.4 + elevationDeg * (-12.79 + elevationDeg * 0.711)))
            else -> -20.772 / te
        }
        return arcsec / 3600.0
    }

    private fun norm360(v: Double): Double {
        var x = v % 360.0
        if (x < 0) x += 360.0
        return x
    }
}
