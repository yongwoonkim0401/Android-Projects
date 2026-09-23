package com.example.peakfinder

import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** 위경도 계산 유틸 (지도 SDK 없이 자체 계산). */
object Geo {

    private const val EARTH_R = 6371008.8

    /** 두 지점 사이 거리(m) - Haversine */
    fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val rad = Math.PI / 180.0
        val dLat = (lat2 - lat1) * rad
        val dLon = (lon2 - lon1) * rad
        val s = sin(dLat / 2) * sin(dLat / 2) +
                cos(lat1 * rad) * cos(lat2 * rad) * sin(dLon / 2) * sin(dLon / 2)
        return 2 * EARTH_R * asin(minOf(1.0, sqrt(s)))
    }

    /** 진북 기준 방위각(도, 0=북 / 90=동) */
    fun bearingDegrees(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val rad = Math.PI / 180.0
        val p1 = lat1 * rad
        val p2 = lat2 * rad
        val dLon = (lon2 - lon1) * rad
        val y = sin(dLon) * cos(p2)
        val x = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dLon)
        return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
    }


    /** 각도 차이를 -180..180 으로 정규화 */
    fun normalizeDelta(deg: Double): Double {
        var d = deg % 360.0
        if (d > 180) d -= 360.0
        if (d < -180) d += 360.0
        return d
    }

    /** 두 좌표가 사실상 같은 지점인지 (중복 제거용) */
    fun isSamePlace(lat1: Double, lon1: Double, lat2: Double, lon2: Double, tolM: Double = 400.0) =
        distanceMeters(lat1, lon1, lat2, lon2) < tolM

    fun formatDistance(m: Double): String =
        if (m < 1000) "${m.toInt()}m" else String.format("%.1fkm", m / 1000.0)

    /** 방위각 → 16방위 한글 표기 */
    fun compassName(deg: Double): String {
        val names = arrayOf("북", "북북동", "북동", "동북동", "동", "동남동", "남동", "남남동",
            "남", "남남서", "남서", "서남서", "서", "서북서", "북서", "북북서")
        val idx = (((deg % 360.0) + 360.0) % 360.0 / 22.5 + 0.5).toInt() % 16
        return names[idx]
    }

    /** 관측자/대상 고도를 알 때의 앙각(라디안). 지구 곡률 + 대기 굴절(0.13) 보정 포함 */
    fun elevationAngle(distanceM: Double, observerEle: Double, targetEle: Double): Double {
        if (distanceM < 1.0) return 0.0
        val drop = (1.0 - 0.13) * distanceM * distanceM / (2 * EARTH_R)
        return atan2(targetEle - observerEle - drop, distanceM)
    }

}
