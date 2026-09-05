package com.example.peakfinder

import android.content.Context
import android.location.Location
import android.net.Uri
import android.os.Build
import org.json.JSONObject
import java.util.Locale
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToLong

/**
 * 봉우리 해발고도 조회.
 *
 * 카카오·네이버 장소 API 는 고도를 주지 않으므로 별도 소스를 쓴다. 우선순위는
 *
 *   1) 앱에 넣어둔 표(assets/peaks_kr.csv)  — 오프라인, 네트워크 0, 공식 표고
 *   2) 저장된 캐시                          — 한 번 조회한 좌표는 다시 묻지 않는다
 *   3) DEM 고도 API(OpenTopoData srtm30m)   — 키 불필요, 모든 지점 커버
 *
 * 조회는 봉우리 목록이 새로 만들어질 때만(=1km 이상 이동하거나 새로고침) 일어나고,
 * 결과는 영구 캐시에 남기 때문에 평상시 전력 소모에는 영향이 없다.
 */
object Elevation {

    /** 한국 근처 지오이드고(타원체고 - 해발고도) 근사값. MSL 고도를 못 얻을 때 보정용. */
    private const val KOREA_GEOID_M = 25.0

    /** 서 있는 사람의 눈높이 */
    const val EYE_HEIGHT_M = 1.6

    /** 관측자(내 위치)의 해발고도. Android 14+ 는 보정된 MSL 값을 그대로 쓴다. */
    fun observerMsl(location: Location): Double =
        if (Build.VERSION.SDK_INT >= 34 && location.hasMslAltitude()) {
            location.mslAltitudeMeters
        } else {
            location.altitude - KOREA_GEOID_M
        }
}

/**
 * "위도,경도"(소수 4자리 ≈ 11m)를 키로 쓰는 영구 고도 캐시.
 *
 * 지형 고도(TERRAIN)와 봉우리 정상 고도(PEAK)는 저장소를 나눠 쓴다.
 * 정상 고도는 주변 격자의 최고값이라 "그 좌표의 지형 고도"와는 다른 값이기 때문이다.
 */
class ElevationCache(context: Context, name: String) {

    private val sp = context.getSharedPreferences(name, Context.MODE_PRIVATE)

    fun get(lat: Double, lon: Double): Double? = get(key(lat, lon))

    fun get(key: String): Double? {
        val v = sp.getFloat(key, Float.NaN)
        return if (v.isNaN()) null else v.toDouble()
    }

    fun put(lat: Double, lon: Double, value: Double) {
        sp.edit().putFloat(key(lat, lon), value.toFloat()).apply()
    }

    fun putAll(values: Map<String, Double>) {
        if (values.isEmpty()) return
        val e = sp.edit()
        values.forEach { (k, v) -> e.putFloat(k, v.toFloat()) }
        e.apply()
    }

    companion object {
        const val TERRAIN = "peakfinder_elev"
        const val PEAK = "peakfinder_peak"

        fun key(lat: Double, lon: Double): String =
            String.format(Locale.US, "%.4f,%.4f", lat, lon)
    }
}

/**
 * assets/peaks_kr.csv 로 넣어 둔 산 높이 표(있을 때만 사용).
 *
 * 형식: 헤더가 있으면 열 이름으로 찾고(산이름/위도/경도/높이 또는 name/lat/lon/elev),
 * 없으면 `이름,위도,경도,높이` 순서로 읽는다. UTF-8 과 EUC-KR 을 모두 지원한다.
 * (공공데이터포털 "전국산정보표준데이터" 같은 표를 그대로 넣으면 된다)
 */
class PeakHeightTable(private val context: Context) {

    private class Row(val name: String, val lat: Double, val lon: Double, val ele: Double)

    private var rows: List<Row>? = null

    val available: Boolean
        get() = load().isNotEmpty()

    private fun load(): List<Row> {
        rows?.let { return it }
        val parsed = try {
            val bytes = context.assets.open(ASSET).use { it.readBytes() }
            var text = String(bytes, Charsets.UTF_8)
            if (text.contains('�')) text = String(bytes, charset("EUC-KR"))
            parse(text)
        } catch (_: Exception) {
            emptyList()
        }
        rows = parsed
        return parsed
    }

    private fun parse(text: String): List<Row> {
        val out = ArrayList<Row>()
        var iName = 0
        var iLat = 1
        var iLon = 2
        var iEle = 3
        var first = true
        text.lineSequence().forEach { raw ->
            val line = raw.trim()
            if (line.isEmpty()) return@forEach
            val cols = splitCsv(line)
            if (first) {
                first = false
                val header = cols.map { it.trim().lowercase() }
                fun find(vararg keys: String) =
                    header.indexOfFirst { h -> keys.any { h.contains(it) } }
                val n = find("산이름", "명칭", "봉우리", "name")
                val la = find("위도", "lat")
                val lo = find("경도", "lon", "lng")
                val el = find("높이", "고도", "해발", "elev", "height", "altitude")
                if (n >= 0 && la >= 0 && lo >= 0 && el >= 0) {
                    iName = n; iLat = la; iLon = lo; iEle = el
                    return@forEach              // 헤더 줄이므로 건너뛴다
                }
                // 헤더가 아니면 아래 공통 처리로 이어서 파싱한다
            }
            val maxIdx = max(max(iName, iLat), max(iLon, iEle))
            if (cols.size <= maxIdx) return@forEach
            val lat = cols[iLat].trim().toDoubleOrNull() ?: return@forEach
            val lon = cols[iLon].trim().toDoubleOrNull() ?: return@forEach
            val ele = cols[iEle].trim().toDoubleOrNull() ?: return@forEach
            val name = cols[iName].trim().trim('"')
            if (name.isEmpty()) return@forEach
            out.add(Row(name, lat, lon, ele))
        }
        return out
    }

    private fun splitCsv(line: String): List<String> {
        val out = ArrayList<String>()
        val sb = StringBuilder()
        var quoted = false
        for (c in line) {
            when {
                c == '"' -> quoted = !quoted
                c == ',' && !quoted -> {
                    out.add(sb.toString()); sb.setLength(0)
                }
                else -> sb.append(c)
            }
        }
        out.add(sb.toString())
        return out
    }

    private fun norm(s: String) = s.replace(" ", "").substringBefore("(").trim()

    /** 이름이 같으면 2km, 이름이 달라도 400m 안이면 같은 봉우리로 본다 */
    fun lookup(name: String, lat: Double, lon: Double): Double? {
        val list = load()
        if (list.isEmpty()) return null
        val target = norm(name)
        var byName: Row? = null
        var byNameDist = Double.MAX_VALUE
        var byPos: Row? = null
        var byPosDist = Double.MAX_VALUE
        for (r in list) {
            val d = Geo.distanceMeters(lat, lon, r.lat, r.lon)
            if (d < 2000 && norm(r.name) == target && d < byNameDist) {
                byName = r; byNameDist = d
            }
            if (d < 400 && d < byPosDist) {
                byPos = r; byPosDist = d
            }
        }
        return (byName ?: byPos)?.ele
    }

    private companion object {
        const val ASSET = "peaks_kr.csv"
    }
}

/**
 * DEM(수치표고모델) 고도 조회 — OpenTopoData 공개 API(srtm30m, 약 30m 격자).
 * 키가 필요 없는 대신 공개 인스턴스 제한이 있다: 요청당 좌표 100개, 초당 1회, 하루 1000회.
 */
object DemElevationApi {

    private const val URL = "https://api.opentopodata.org/v1/srtm30m"
    const val MAX_POINTS = 100

    /** 백그라운드 스레드에서 호출. 실패하면 null, 개별 값이 없으면 그 자리만 NaN */
    fun lookup(points: List<DoubleArray>): DoubleArray? {
        if (points.isEmpty()) return DoubleArray(0)
        val locs = StringBuilder()
        points.forEach {
            if (locs.isNotEmpty()) locs.append('|')
            locs.append(String.format(Locale.US, "%.6f,%.6f", it[0], it[1]))
        }
        val url = Uri.parse(URL).buildUpon()
            .appendQueryParameter("locations", locs.toString())
            .build().toString()
        val body = Http.get(url) ?: return null
        return try {
            val obj = JSONObject(body)
            if (obj.optString("status") != "OK") return null
            val arr = obj.optJSONArray("results") ?: return null
            DoubleArray(points.size) { i ->
                val o = arr.optJSONObject(i)
                if (o == null || o.isNull("elevation")) Double.NaN else o.optDouble("elevation")
            }
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * 좌표 목록의 지형 고도를 "캐시 → DEM API" 순으로 채운다.
 * 고도 조회와 가림 판정이 같은 캐시를 공유하므로, 한 번 훑은 지형은 다시 묻지 않는다.
 */
class TerrainQuery(context: Context) {

    val cache = ElevationCache(context, ElevationCache.TERRAIN)

    /**
     * @param points 조회할 좌표들(중복은 알아서 합쳐진다)
     * @param maxRequests DEM API 호출 상한 (공개 인스턴스 하루 1000회 제한 대비)
     * @return 좌표키 → 고도. 못 얻은 좌표는 결과에서 빠진다.
     */
    fun fetch(points: List<DoubleArray>, maxRequests: Int, useDem: Boolean): HashMap<String, Double> {
        val result = HashMap<String, Double>(points.size * 2)
        val missing = LinkedHashMap<String, DoubleArray>()
        for (p in points) {
            val k = ElevationCache.key(p[0], p[1])
            if (result.containsKey(k) || missing.containsKey(k)) continue
            val cached = cache.get(k)
            if (cached != null) result[k] = cached else missing[k] = p
        }
        if (!useDem || missing.isEmpty()) return result

        val fresh = HashMap<String, Double>(missing.size * 2)
        val keys = missing.keys.toList()
        val coords = missing.values.toList()
        var index = 0
        var requests = 0
        while (index < coords.size && requests < maxRequests) {
            val end = minOf(index + DemElevationApi.MAX_POINTS, coords.size)
            if (requests > 0) {
                try {
                    Thread.sleep(1200)          // 공개 API 제한(초당 1회)
                } catch (_: InterruptedException) {
                    break
                }
            }
            val values = DemElevationApi.lookup(coords.subList(index, end)) ?: break
            requests++
            for (i in values.indices) {
                val v = values[i]
                if (!v.isNaN()) fresh[keys[index + i]] = v
            }
            index = end
        }
        cache.putAll(fresh)
        result.putAll(fresh)
        return result
    }

    /** 좌표를 약 55m 격자에 맞춰 반올림 — 캐시 적중률을 높이고 중복 조회를 줄인다 */
    fun snap(v: Double): Double = (v / SNAP).roundToLong() * SNAP

    private companion object {
        const val SNAP = 0.0005
    }
}

/**
 * 봉우리 목록의 고도를 채운다. 백그라운드 스레드에서 한 번에 호출할 것.
 *
 * 표/캐시로 해결되지 않는 봉우리만 DEM API 에 묻는다. 장소 검색 좌표는 정상에서
 * 수백 m 벗어나 있을 수 있고 30m 격자 DEM 은 뾰족한 정상을 낮게 깎아 읽으므로,
 * 정상 주변을 격자로 훑어 가장 높은 값을 정상 고도로 쓴다.
 */
class ElevationResolver(context: Context) {

    private val peakCache = ElevationCache(context, ElevationCache.PEAK)
    private val table = PeakHeightTable(context)
    private val terrain = TerrainQuery(context)

    /** @return 값이 하나라도 채워졌으면 true */
    fun resolve(peaks: List<Peak>, useDem: Boolean): Boolean {
        var changed = false
        val pending = ArrayList<Peak>()

        for (p in peaks) {
            val fromTable = table.lookup(p.name, p.lat, p.lon)
            if (fromTable != null) {
                p.elevationM = fromTable
                p.elevationSource = "표"
                changed = true
                continue
            }
            val cached = peakCache.get(p.lat, p.lon)
            if (cached != null) {
                p.elevationM = cached
                p.elevationSource = "DEM"
                changed = true
                continue
            }
            pending.add(p)
        }
        if (!useDem || pending.isEmpty()) return changed

        // 각도 오차가 크게 보이는 가까운 봉우리에 표본을 더 많이 배분한다.
        val budget = MAX_REQUESTS * DemElevationApi.MAX_POINTS
        val points = ArrayList<DoubleArray>(budget)
        val gridKeys = HashMap<Peak, MutableList<String>>()
        for (p in pending) {                                   // 가까운 순으로 정렬돼 있다
            val (half, stepM) = when {
                p.distanceM < 4000 -> 2 to 80.0                // 5x5, ±160m
                p.distanceM < 10000 -> 1 to 120.0              // 3x3, ±120m
                else -> 0 to 0.0                               // 중심점 1개
            }
            val side = 2 * half + 1
            val useHalf = if (points.size + side * side > budget) 0 else half
            if (points.size + (2 * useHalf + 1) * (2 * useHalf + 1) > budget) break

            val dLat = stepM / 111_320.0
            val dLon = if (useHalf == 0) 0.0
            else stepM / (111_320.0 * max(0.2, cos(Math.toRadians(p.lat))))
            val keys = ArrayList<String>((2 * useHalf + 1) * (2 * useHalf + 1))
            for (a in -useHalf..useHalf) for (b in -useHalf..useHalf) {
                val lat = p.lat + a * dLat
                val lon = p.lon + b * dLon
                points.add(doubleArrayOf(lat, lon))
                keys.add(ElevationCache.key(lat, lon))
            }
            gridKeys[p] = keys
        }

        val heights = terrain.fetch(points, MAX_REQUESTS, useDem = true)
        for ((p, keys) in gridKeys) {
            var best = Double.NaN
            for (k in keys) {
                val v = heights[k] ?: continue
                if (best.isNaN() || v > best) best = v
            }
            if (best.isNaN()) continue
            p.elevationM = best
            p.elevationSource = "DEM"
            peakCache.put(p.lat, p.lon, best)      // 다음부터는 격자 조회 없이 재사용
            changed = true
        }
        return changed
    }

    val hasTable: Boolean
        get() = table.available

    private companion object {
        /** 한 번 새로고침할 때 DEM API 를 부르는 최대 횟수 (하루 1000회 제한 대비) */
        const val MAX_REQUESTS = 4
    }
}
