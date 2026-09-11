package com.example.peakfinder

import android.content.Context
import kotlin.math.ceil

/**
 * 가림(occlusion) 판정.
 *
 * 앞 능선에 가려 실제로는 보이지 않는 봉우리를 걸러낸다. 방법은 지형 단면 비교다.
 *
 *   1) 내 위치 → 봉우리 직선 위를 일정 간격으로 찍어 그 지점들의 지형 고도를 얻는다(DEM).
 *   2) 각 지점의 앙각(지구 곡률 + 대기 굴절 보정 포함)을 구한다.
 *   3) 그중 가장 큰 앙각이 봉우리 자체의 앙각보다 높으면 시선이 막힌 것 → 가려짐.
 *
 * 고도 캐시를 [ElevationResolver] 와 공유하므로 한 번 훑은 지형은 다시 조회하지 않는다.
 * 판정은 봉우리 목록이 새로 만들어질 때만 백그라운드에서 한 번 돈다.
 */
class VisibilityResolver(context: Context) {

    private val terrain = TerrainQuery(context)

    /** 마지막 판정에 사용한 관측자 눈높이 고도(해발 m). 라벨 앙각 계산과 값을 맞추기 위해 공개한다. */
    var observerEyeM: Double? = null
        private set

    /**
     * @param observerMsl GPS 가 알려준 해발고도(눈높이 근처)
     * @param maxPeaks 판정할 봉우리 수 (가까운 순). 화면에 그릴 만큼만 본다.
     * @return 판정 결과가 하나라도 바뀌었으면 true
     */
    fun resolve(
        obsLat: Double, obsLon: Double, observerMsl: Double,
        peaks: List<Peak>, maxPeaks: Int
    ): Boolean {
        // 화면에 실제로 라벨이 붙을 봉우리부터 판정한다.
        // 라벨은 "크게 보이는(앙각이 큰)" 순으로 자리를 잡으므로 여기서도 같은 기준을 쓴다.
        val candidates = peaks
            .filter { p ->
                val ele = p.elevationM
                ele != null && p.distanceM >= MIN_DISTANCE_M
            }
            .sortedByDescending { p ->
                Geo.elevationAngle(p.distanceM, observerMsl, p.elevationM ?: 0.0)
            }
            .take(maxPeaks)
        if (candidates.isEmpty()) return false

        // ── 표본 좌표 만들기 ──
        val points = ArrayList<DoubleArray>()
        val sampleKeys = HashMap<Peak, List<Pair<String, Double>>>()   // 좌표키 → 그 지점까지 거리

        val obsLatS = terrain.snap(obsLat)
        val obsLonS = terrain.snap(obsLon)
        points.add(doubleArrayOf(obsLatS, obsLonS))

        for (p in candidates) {
            val d = p.distanceM
            val step = (d / TARGET_SAMPLES).coerceIn(MIN_STEP_M, MAX_STEP_M)
            // 정상 자신의 사면에 가려지는 일이 없도록 봉우리 앞쪽 구간은 제외한다
            val farMargin = maxOf(FAR_MARGIN_M, d * 0.06)
            val last = d - farMargin
            if (last <= NEAR_SKIP_M) continue
            val n = ceil((last - NEAR_SKIP_M) / step).toInt().coerceIn(3, MAX_SAMPLES)
            val list = ArrayList<Pair<String, Double>>(n)
            for (i in 0 until n) {
                val di = NEAR_SKIP_M + (last - NEAR_SKIP_M) * (i + 1) / n
                val t = di / d
                val lat = terrain.snap(obsLat + (p.lat - obsLat) * t)
                val lon = terrain.snap(obsLon + (p.lon - obsLon) * t)
                points.add(doubleArrayOf(lat, lon))
                list.add(ElevationCache.key(lat, lon) to di)
            }
            sampleKeys[p] = list
        }
        if (sampleKeys.isEmpty()) return false

        val heights = terrain.fetch(points, MAX_REQUESTS, useDem = true)
        if (heights.isEmpty()) return false

        // ── 관측자 눈높이 ──
        // DEM 지면 + 눈높이와 GPS 해발고도 중 높은 쪽을 쓴다(건물·전망대 위일 수도 있으므로).
        val ground = heights[ElevationCache.key(obsLatS, obsLonS)]
        val eye = if (ground != null) maxOf(observerMsl, ground + Elevation.EYE_HEIGHT_M)
        else observerMsl
        observerEyeM = eye

        // ── 판정 ──
        var changed = false
        for ((p, samples) in sampleKeys) {
            val peakEle = p.elevationM ?: continue
            var known = 0
            var maxAngle = -Math.PI
            for ((key, di) in samples) {
                val h = heights[key] ?: continue
                known++
                val a = Geo.elevationAngle(di, eye, h)
                if (a > maxAngle) maxAngle = a
            }
            if (known < samples.size / 2) continue           // 자료가 너무 부족하면 판정 보류
            val peakAngle = Geo.elevationAngle(p.distanceM, eye, peakEle)
            // DEM 오차를 감안해 여유를 두고, 확실히 넘어설 때만 "가려짐"으로 본다
            val blocked = maxAngle > peakAngle + MARGIN_RAD
            if (p.visible != !blocked) {
                p.visible = !blocked
                changed = true
            }
        }
        return changed
    }

    private companion object {
        /** 이보다 가까운 봉우리는 판정하지 않는다 */
        const val MIN_DISTANCE_M = 300.0

        /** 시작점 근처(발밑)는 건너뛴다 */
        const val NEAR_SKIP_M = 60.0

        /** 정상 부근은 제외해야 봉우리가 자기 사면에 가려지지 않는다 */
        const val FAR_MARGIN_M = 250.0

        const val TARGET_SAMPLES = 16
        const val MIN_STEP_M = 150.0
        const val MAX_STEP_M = 600.0
        const val MAX_SAMPLES = 20

        /** 약 0.15도 — DEM 오차로 멀쩡한 봉우리를 지우지 않기 위한 여유 */
        const val MARGIN_RAD = 0.0026

        /** 한 번 새로고침할 때 DEM API 호출 상한 */
        const val MAX_REQUESTS = 6
    }
}
