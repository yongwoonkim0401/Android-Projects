package com.example.peakfinder

import android.content.Context
import android.location.Geocoder
import android.os.Handler
import android.os.Looper
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 카카오(주 검색) + 네이버(보완 검색) 결과를 합쳐 주변 봉우리 목록을 만든다.
 *
 * - 카카오: REST 키가 있으면 로컬 REST API, 없으면 JS SDK(WebView)로 검색
 * - 네이버: 검색 API 키가 있을 때만, 현재 행정구역 이름으로 보완 검색
 */
class PeakRepository(
    private val context: Context,
    private val jsSearch: KakaoJsPlaceSearch
) {

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()

    var busy = false
        private set

    /** 마지막 검색 위치 (여기서 일정 거리 이상 벗어나면 다시 검색) */
    var lastLat = Double.NaN
        private set
    var lastLon = Double.NaN
        private set

    fun shouldRefresh(lat: Double, lon: Double, moveThresholdM: Double = 1000.0): Boolean {
        if (lastLat.isNaN()) return true
        return Geo.distanceMeters(lastLat, lastLon, lat, lon) > moveThresholdM
    }

    private val elevationResolver = ElevationResolver(context)
    private val visibilityResolver = VisibilityResolver(context)

    init {
        // 봉우리 표는 1만 줄이 넘어 첫 파싱에 시간이 걸린다. 미리 백그라운드에서 읽어 둔다.
        io.execute { elevationResolver.hasTable }
    }

    /** 고도를 가진 표(assets/peaks_kr.csv)가 들어 있는지 */
    fun hasHeightTable() = elevationResolver.hasTable

    /** 가림 판정에 사용한 관측자 눈높이 고도(해발 m). 라벨 앙각도 이 값에 맞춘다. */
    val observerEyeM: Double?
        get() = visibilityResolver.observerEyeM

    /**
     * 주변 봉우리 검색. 콜백은 메인 스레드.
     * @param cb (봉우리 목록, 상태/오류 메시지) — 검색이 끝나면 곧바로 한 번
     * @param onElevations 고도/가림 판정이 채워질 때마다 한 번씩 더
     *                     (표·캐시면 즉시, DEM 조회면 잠시 뒤)
     */
    fun refresh(
        lat: Double, lon: Double, observerMsl: Double,
        onElevations: (List<Peak>) -> Unit = {},
        cb: (List<Peak>, String?) -> Unit
    ) {
        if (busy) return
        busy = true
        lastLat = lat
        lastLon = lon

        val radius = Prefs.radiusM(context)
        val collected = ArrayList<Peak>()
        val notes = ArrayList<String>()
        var remaining = if (NaverLocalSearch.available()) 2 else 1

        fun done() {
            remaining--
            if (remaining > 0) return
            busy = false
            val peaks = finalize(collected, lat, lon)
            cb(peaks, notes.joinToString(" / ").ifBlank { null })
            if (peaks.isNotEmpty()) {
                resolveElevations(peaks, lat, lon, observerMsl, onElevations)
            }
        }

        // ── 카카오 ──
        if (KakaoRestPlaceSearch.available()) {
            io.execute {
                val list = try {
                    KakaoRestPlaceSearch.search(lat, lon, radius)
                } catch (e: Exception) {
                    main.post { notes.add("카카오 검색 오류: ${e.message}") }
                    emptyList()
                }
                main.post {
                    collected.addAll(list)
                    done()
                }
            }
        } else {
            jsSearch.search(lat, lon, radius) { list, err ->
                collected.addAll(list)
                if (err != null) notes.add(err)
                done()
            }
        }

        // ── 네이버 (보완) ──
        if (NaverLocalSearch.available()) {
            io.execute {
                val region = regionName(lat, lon)
                val list = try {
                    NaverLocalSearch.searchPeaks(region)
                } catch (_: Exception) {
                    emptyList()
                }
                main.post {
                    collected.addAll(list)
                    done()
                }
            }
        }
    }

    /**
     * 고도 채우기. 표/캐시로 끝나면 네트워크를 쓰지 않고, 남은 것만 DEM API 에 묻는다.
     * 검색 결과는 이미 화면에 나가 있으므로 여기서는 채워진 뒤 한 번 더 알려주기만 한다.
     */
    private fun resolveElevations(
        peaks: List<Peak>, lat: Double, lon: Double, observerMsl: Double,
        onElevations: (List<Peak>) -> Unit
    ) {
        val useDem = Prefs.useDemElevation(context)
        val occlusion = Prefs.occlusionCheck(context) && useDem
        // 지형 단면은 봉우리당 최대 20점이라, DEM 호출 상한(6회 = 600점) 안에 들도록 제한한다
        val maxPeaks = minOf(Prefs.maxLabels(context), 30)
        io.execute {
            // 1) 높이 먼저 채우고 바로 화면에 반영 (라벨 세로 위치가 정해진다)
            val heightsChanged = try {
                elevationResolver.resolve(peaks, useDem, lat, lon)
            } catch (_: Exception) {
                false
            }
            if (heightsChanged) main.post { onElevations(peaks) }

            // 2) 이어서 가림 판정 (지형 단면을 훑어야 해서 시간이 더 걸린다)
            if (!occlusion) return@execute
            val visibilityChanged = try {
                visibilityResolver.resolve(lat, lon, observerMsl, peaks, maxPeaks)
            } catch (_: Exception) {
                false
            }
            if (visibilityChanged) main.post { onElevations(peaks) }
        }
    }

    /** 현재 좌표의 행정구역 이름 (네이버 지역검색 질의어용) */
    private fun regionName(lat: Double, lon: Double): String = try {
        @Suppress("DEPRECATION")
        val addrs = Geocoder(context, Locale.KOREA).getFromLocation(lat, lon, 1)
        val a = addrs?.firstOrNull()
        listOfNotNull(a?.adminArea, a?.subAdminArea ?: a?.locality).joinToString(" ").trim()
    } catch (_: Exception) {
        ""
    }

    /** 중복 제거 + 거리/방위 계산 + 표시 거리 제한 */
    private fun finalize(raw: List<Peak>, lat: Double, lon: Double): List<Peak> {
        val maxDist = Prefs.maxDistanceM(context).toDouble()

        // 표(assets/peaks_kr.csv)가 있으면 표를 먼저 넣는다.
        //
        // 카카오 키워드 검색은 거리순 45건이 최대라 주변의 작은 봉우리들이 자리를 채우면
        // 정작 멀리 있는 큰 산이 결과에서 빠진다. 표는 건수·반경 제한이 없고 좌표도 정상이라
        // 표가 있으면 표를 주 소스로 삼고, 표에 없는 곳만 장소 검색 결과로 보충한다.
        val ordered = ArrayList<Peak>(raw.size + 64)
        val tablePeaks = elevationResolver.tablePeaks(lat, lon, maxDist)
        ordered.addAll(tablePeaks)
        if (tablePeaks.isEmpty()) {
            ordered.addAll(raw)
        } else {
            raw.forEach {
                if (!elevationResolver.coveredByTable(it.name, it.lat, it.lon)) ordered.add(it)
            }
        }

        val minEle = Prefs.minElevationM(context).toDouble()
        val result = ArrayList<Peak>()
        for (p in ordered) {
            p.distanceM = Geo.distanceMeters(lat, lon, p.lat, p.lon)
            p.bearingDeg = Geo.bearingDegrees(lat, lon, p.lat, p.lon)
            if (p.distanceM > maxDist) continue
            if (p.distanceM < 30) continue                       // 현 위치와 같은 지점
            // 낮은 언덕은 뺀다. 높이를 아직 모르는 것(장소 검색 결과)은 남겨 두고
            // 고도가 채워진 뒤 화면에서 다시 거른다.
            val ele = p.elevationM
            if (ele != null && ele < minEle) continue
            val dup = result.any {
                it.name == p.name && Geo.isSamePlace(it.lat, it.lon, p.lat, p.lon, 1500.0)
            } || result.any { Geo.isSamePlace(it.lat, it.lon, p.lat, p.lon, 120.0) }
            if (dup) continue
            result.add(p)
        }
        result.sortBy { it.distanceM }
        // 상한을 거리순으로 자르면 또 큰 산이 잘린다 → 높은 순으로 남기고 다시 거리순 정렬
        return if (result.size > MAX_PEAKS) {
            result.sortedByDescending { it.elevationM ?: 0.0 }
                .take(MAX_PEAKS)
                .sortedBy { it.distanceM }
        } else {
            result
        }
    }

    private companion object {
        /** 화면에 후보로 들고 있을 봉우리 상한 */
        const val MAX_PEAKS = 200
    }

    fun shutdown() {
        io.shutdownNow()
    }
}
