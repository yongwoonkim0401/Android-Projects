package com.example.peakfinder

import android.content.Context
import android.location.Location
import android.net.Uri
import android.os.Build
import org.json.JSONObject
import java.util.Locale
import kotlin.math.atan2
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
 * 지형 고도 캐시. 봉우리 정상은 위치까지 같이 저장해야 해서 [SummitCache] 를 따로 둔다.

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

        fun key(lat: Double, lon: Double): String =
            String.format(Locale.US, "%.4f,%.4f", lat, lon)
    }
}

/**
 * 봉우리 정상 캐시.
 *
 * 장소 검색이 준 대표 좌표를 키로, 찾아낸 **정상의 높이와 좌표**를 함께 저장한다.
 * (정상 높이는 주변 격자의 최고값이라 "그 좌표의 지형 고도"와는 다른 값이므로
 *  지형 캐시와 저장소를 나눈다)
 */
class SummitCache(context: Context) {

    class Summit(val ele: Double, val lat: Double, val lon: Double)

    // 탐색 규칙이 바뀌면 이름 뒤 숫자를 올려 예전에 잘못 저장된 정상 좌표를 버린다
    private val sp = context.getSharedPreferences("peakfinder_summit2", Context.MODE_PRIVATE)

    fun get(lat: Double, lon: Double): Summit? {
        val raw = sp.getString(ElevationCache.key(lat, lon), null) ?: return null
        val parts = raw.split(",")
        if (parts.size != 3) return null
        val e = parts[0].toDoubleOrNull() ?: return null
        val la = parts[1].toDoubleOrNull() ?: return null
        val lo = parts[2].toDoubleOrNull() ?: return null
        return Summit(e, la, lo)
    }

    fun put(lat: Double, lon: Double, s: Summit) {
        sp.edit().putString(
            ElevationCache.key(lat, lon),
            String.format(Locale.US, "%.1f,%.6f,%.6f", s.ele, s.lat, s.lon)
        ).apply()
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

    /** 표에 들어 있는 한 줄 — 이름·좌표·높이 */
    class Row(val name: String, val lat: Double, val lon: Double, val ele: Double?)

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
                val el = find("높이", "고도", "해발", "ele", "height", "altitude")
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
            // 고도 칸이 비어 있어도 좌표·이름은 쓸모가 있으므로 버리지 않는다
            val ele = cols[iEle].trim().toDoubleOrNull()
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

    /**
     * 이름이 같으면 2km, 이름이 달라도 400m 안이면 같은 봉우리로 본다.
     * 표의 좌표는 대개 정상 좌표라 높이와 함께 위치도 같이 쓴다.
     */
    fun lookup(name: String, lat: Double, lon: Double): Row? {
        val list = load()
        if (list.isEmpty()) return null
        val target = norm(name)
        var byName: Row? = null
        var byNameDist = Double.MAX_VALUE
        var byPos: Row? = null
        var byPosDist = Double.MAX_VALUE
        for (r in list) {
            // 이름 매칭 창(2km)보다 넉넉한 사각형으로 먼저 걸러 거리 계산을 줄인다
            if (r.lat < lat - 0.025 || r.lat > lat + 0.025) continue
            if (r.lon < lon - 0.03 || r.lon > lon + 0.03) continue
            val d = Geo.distanceMeters(lat, lon, r.lat, r.lon)
            if (d < 2000 && norm(r.name) == target && d < byNameDist) {
                byName = r; byNameDist = d
            }
            if (d < 400 && d < byPosDist) {
                byPos = r; byPosDist = d
            }
        }
        return byName ?: byPos
    }

    /**
     * 반경 안의 봉우리를 모두 돌려준다.
     *
     * 표는 장소 검색과 달리 건수·반경 제한이 없어서, 멀리 있는 큰 산이 잘려 나가지 않는다.
     * (카카오 키워드 검색은 거리순 45건이 최대라 주변 작은 봉우리에 밀린다)
     */
    fun near(lat: Double, lon: Double, radiusM: Double): List<Row> {
        val list = load()
        if (list.isEmpty()) return emptyList()
        val out = ArrayList<Row>()
        // 사각형으로 먼저 거르고(값싼 비교) 남은 것만 정확히 잰다
        val dLat = radiusM / 111_320.0
        val dLon = radiusM / (111_320.0 * max(0.2, cos(Math.toRadians(lat))))
        for (r in list) {
            if (r.lat < lat - dLat || r.lat > lat + dLat) continue
            if (r.lon < lon - dLon || r.lon > lon + dLon) continue
            if (Geo.distanceMeters(lat, lon, r.lat, r.lon) <= radiusM) out.add(r)
        }
        return out
    }

    /** 이 좌표 근처에 표의 봉우리가 있는지 (중복 추가 방지용) */
    fun hasNear(lat: Double, lon: Double, radiusM: Double): Boolean {
        val list = load()
        if (list.isEmpty()) return false
        return list.any { Geo.distanceMeters(lat, lon, it.lat, it.lon) <= radiusM }
    }

    /**
     * 같은 이름의 봉우리가 표에 있는지.
     *
     * 장소 검색은 "○○산" 을 등산로 입구·주차장 자리에 찍어 주기도 한다. 그 좌표를 그대로 쓰면
     * 정상과 1~2km 떨어져 근처 산일수록 엉뚱한 방향에 라벨이 붙는다. 표에 같은 이름이 있으면
     * 표(정상 좌표)만 남기고 장소 검색 결과는 버린다.
     */
    fun hasNamed(name: String, lat: Double, lon: Double, radiusM: Double): Boolean {
        val list = load()
        if (list.isEmpty()) return false
        val target = norm(name)
        if (target.isEmpty()) return false
        return list.any {
            norm(it.name) == target && Geo.distanceMeters(lat, lon, it.lat, it.lon) <= radiusM
        }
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
 * 봉우리의 **정상 위치와 높이**를 채운다. 백그라운드 스레드에서 한 번에 호출할 것.
 *
 * 장소 검색이 주는 좌표는 산 입구나 산 중심인 경우가 많아, 그 좌표로 방위를 계산하면
 * 마커가 영상 속 실제 정상에서 옆으로 벗어난다. 그래서 높이만 구하는 게 아니라
 * **정상 좌표 자체를 찾아 봉우리 위치를 그리로 옮긴다.**
 *
 *   1) 표(assets/peaks_kr.csv) 에 있으면 표의 좌표·높이를 그대로 쓴다
 *   2) 캐시에 있으면 저장해 둔 정상 좌표·높이를 쓴다
 *   3) DEM 으로 2단계 탐색: 대표 좌표 주변을 성기게 훑어 후보를 찾고(1단계),
 *      가까운 봉우리는 후보 주변을 촘촘히 다시 훑어(2단계) 정상을 확정한다
 */
class ElevationResolver(context: Context) {

    private val summitCache = SummitCache(context)
    private val table = PeakHeightTable(context)
    private val terrain = TerrainQuery(context)

    /** @return 값이 하나라도 채워졌으면 true */
    fun resolve(peaks: List<Peak>, useDem: Boolean, obsLat: Double, obsLon: Double): Boolean {
        var changed = false
        val pending = ArrayList<Peak>()
        val origin = HashMap<Peak, DoubleArray>()      // 캐시 키가 될 원래(대표) 좌표

        for (p in peaks) {
            val row = table.lookup(p.name, p.lat, p.lon)
            val rowEle = row?.ele
            if (row != null && rowEle != null) {
                applySummit(p, rowEle, row.lat, row.lon, "표", obsLat, obsLon)
                changed = true
                continue
            }
            if (row != null) {
                // 표에 좌표만 있는 항목: 위치는 표를 믿고 높이는 아래 DEM 으로 채운다
                moveTo(p, row.lat, row.lon, obsLat, obsLon)
                changed = true
            }
            val cached = summitCache.get(p.lat, p.lon)
            if (cached != null) {
                applySummit(p, cached.ele, cached.lat, cached.lon, "DEM", obsLat, obsLon)
                changed = true
                continue
            }
            origin[p] = doubleArrayOf(p.lat, p.lon)
            pending.add(p)
        }
        if (!useDem || pending.isEmpty()) return changed

        // ── 1단계: 대표 좌표 주변을 넓게 훑어 정상 후보 찾기 ──
        //
        // 먼저 모든 봉우리에 중심점 하나씩을 확보해 두고(높이를 못 구하는 봉우리가 없도록),
        // 남는 예산으로 가까운 봉우리부터 격자를 넓힌다. 각도 오차는 가까울수록 크게 보인다.
        val budget = MAX_REQUESTS_COARSE * DemElevationApi.MAX_POINTS
        val coarsePoints = ArrayList<DoubleArray>(budget)
        val coarseCells = HashMap<Peak, MutableList<DoubleArray>>()
        for (p in pending) {
            if (coarsePoints.size >= budget) break
            val center = doubleArrayOf(p.lat, p.lon)
            coarsePoints.add(center)
            coarseCells[p] = mutableListOf(center)
        }
        for (p in pending) {                                   // 가까운 순으로 정렬돼 있다
            val cells = coarseCells[p] ?: continue
            val (half, stepM) = when {
                p.distanceM < 6000 -> 3 to 180.0               // 7x7, ±540m
                p.distanceM < 15000 -> 2 to 180.0              // 5x5, ±360m
                else -> 1 to 200.0                             // 3x3, ±200m
            }
            val extra = (2 * half + 1) * (2 * half + 1) - 1
            if (coarsePoints.size + extra > budget) continue   // 이 봉우리는 중심점만
            for (pt in gridAround(p.lat, p.lon, half, stepM)) {
                if (pt[0] == p.lat && pt[1] == p.lon) continue // 중심점은 이미 넣었다
                coarsePoints.add(pt)
                cells.add(pt)
            }
        }
        val coarseHeights = terrain.fetch(coarsePoints, MAX_REQUESTS_COARSE, useDem = true)

        val best = HashMap<Peak, DoubleArray>()                // [고도, 위도, 경도]
        pickSummit(coarseCells, coarseHeights, origin, best)

        // ── 2단계: 후보 주변을 촘촘히(DEM 격자 수준) 다시 훑어 정상 확정 ──
        val fineBudget = MAX_REQUESTS_FINE * DemElevationApi.MAX_POINTS
        val finePoints = ArrayList<DoubleArray>(fineBudget)
        val fineCells = HashMap<Peak, MutableList<DoubleArray>>()
        for (p in pending) {                                   // 가까운 봉우리부터
            val b = best[p] ?: continue
            if (p.distanceM >= REFINE_DISTANCE_M) continue
            if ((coarseCells[p]?.size ?: 0) <= 1) continue     // 중심점만 본 봉우리는 건너뛴다
            if (finePoints.size + 25 > fineBudget) break
            val cells = gridAround(b[1], b[2], 2, 45.0).toMutableList()   // 5x5, ±90m
            finePoints.addAll(cells)
            fineCells[p] = cells
        }
        if (finePoints.isNotEmpty()) {
            val fineHeights = terrain.fetch(finePoints, MAX_REQUESTS_FINE, useDem = true)
            pickSummit(fineCells, fineHeights, origin, best)
        }

        for ((p, b) in best) {
            val o = origin[p] ?: continue
            applySummit(p, b[0], b[1], b[2], "DEM", obsLat, obsLon)
            // 다음부터는 격자 조회 없이 정상 좌표·높이를 그대로 재사용한다
            summitCache.put(o[0], o[1], SummitCache.Summit(b[0], b[1], b[2]))
            changed = true
        }
        return changed
    }

    /** (2*half+1)^2 격자 좌표 만들기 */
    private fun gridAround(lat: Double, lon: Double, half: Int, stepM: Double): List<DoubleArray> {
        if (half == 0) return listOf(doubleArrayOf(lat, lon))
        val dLat = stepM / 111_320.0
        val dLon = stepM / (111_320.0 * max(0.2, cos(Math.toRadians(lat))))
        val out = ArrayList<DoubleArray>((2 * half + 1) * (2 * half + 1))
        for (a in -half..half) for (b in -half..half) {
            out.add(doubleArrayOf(lat + a * dLat, lon + b * dLon))
        }
        return out
    }

    /**
     * 격자에서 정상으로 볼 지점을 고른다.
     *
     * 그냥 최고점을 고르면 옆에 더 높은 산이 있을 때 그리로 끌려간다(인수봉 → 백운대).
     * 그래서 **점수 = 고도 − 0.1 × 대표 좌표로부터의 거리** 로 고른다.
     * 100m 멀어질 때마다 10m 는 더 높아야 이긴다는 뜻이라,
     * 바로 옆의 자기 정상은 지키면서 멀리 있는 진짜 주봉은 찾아낸다.
     */
    private fun pickSummit(
        cells: Map<Peak, List<DoubleArray>>,
        heights: Map<String, Double>,
        origin: Map<Peak, DoubleArray>,
        best: HashMap<Peak, DoubleArray>
    ) {
        for ((p, points) in cells) {
            val o = origin[p] ?: continue
            // 같은 거리(m)라도 가까운 봉우리일수록 화면에서 크게 틀어진다.
            // 1km 앞 봉우리를 500m 옮기면 27도가 어긋난다. 그래서 미터가 아니라
            // **관측자가 보는 각도**로 감점하고, 각도 상한을 넘으면 아예 후보에서 뺀다.
            val distObs = maxOf(MIN_OBSERVER_DIST_M, p.distanceM)

            fun scoreAt(ele: Double, lat: Double, lon: Double): Double {
                val shift = Geo.distanceMeters(o[0], o[1], lat, lon)
                val angDeg = Math.toDegrees(atan2(shift, distObs))
                if (angDeg > MAX_SHIFT_DEG) return -Double.MAX_VALUE
                return ele - PENALTY_PER_DEG * angDeg
            }

            var bestScore = -Double.MAX_VALUE
            var bestEle = Double.NaN
            var bestLat = 0.0
            var bestLon = 0.0
            best[p]?.let {
                bestEle = it[0]; bestLat = it[1]; bestLon = it[2]
                bestScore = scoreAt(it[0], it[1], it[2])
            }
            for (pt in points) {
                val v = heights[ElevationCache.key(pt[0], pt[1])] ?: continue
                val score = scoreAt(v, pt[0], pt[1])
                if (score > bestScore) {
                    bestScore = score; bestEle = v; bestLat = pt[0]; bestLon = pt[1]
                }
            }
            if (!bestEle.isNaN()) best[p] = doubleArrayOf(bestEle, bestLat, bestLon)
        }
    }

    /** 봉우리를 정상 좌표로 옮기고 높이·거리·방위를 갱신한다 */
    private fun applySummit(
        p: Peak, ele: Double, lat: Double, lon: Double, source: String,
        obsLat: Double, obsLon: Double
    ) {
        p.elevationM = ele
        p.elevationSource = source
        moveTo(p, lat, lon, obsLat, obsLon)
    }

    /** 봉우리 위치를 옮기고 거리·방위를 다시 계산한다 */
    private fun moveTo(p: Peak, lat: Double, lon: Double, obsLat: Double, obsLon: Double) {
        val shift = Geo.distanceMeters(p.lat, p.lon, lat, lon)
        if (shift <= 1.0) return
        p.summitShiftM = shift
        p.lat = lat
        p.lon = lon
        p.distanceM = Geo.distanceMeters(obsLat, obsLon, lat, lon)
        p.bearingDeg = Geo.bearingDegrees(obsLat, obsLon, lat, lon)
    }

    val hasTable: Boolean
        get() = table.available

    /** 표에 들어 있는 반경 안 봉우리들을 [Peak] 으로 (정상 좌표 + 높이가 이미 채워진 상태) */
    fun tablePeaks(lat: Double, lon: Double, radiusM: Double): List<Peak> =
        table.near(lat, lon, radiusM).map { r ->
            Peak(
                name = r.name, lat = r.lat, lon = r.lon,
                category = "표", source = "표",
                elevationM = r.ele, elevationSource = "표"
            )
        }

    /**
     * 표가 이미 담고 있는 봉우리인지 — 같은 자리(300m)이거나, 같은 이름이 5km 안에 있으면 그렇다.
     * (장소 검색이 등산로 입구에 찍어 준 "○○산" 을 정상 좌표를 가진 표 항목으로 대체하기 위함)
     */
    fun coveredByTable(name: String, lat: Double, lon: Double) =
        table.hasNear(lat, lon, 300.0) || table.hasNamed(name, lat, lon, 5000.0)

    private companion object {
        /** 1단계(넓게 훑기) DEM 호출 상한 */
        const val MAX_REQUESTS_COARSE = 4

        /** 2단계(정밀 탐색) DEM 호출 상한 */
        const val MAX_REQUESTS_FINE = 2

        /** 이 거리 안쪽 봉우리만 2단계 정밀 탐색 (가까울수록 각도 오차가 크게 보인다) */
        const val REFINE_DISTANCE_M = 15000.0

        /**
         * 정상 선택 점수의 각도 감점 (도 당 m).
         * 화면에서 1도 옮겨 가려면 30m 는 더 높아야 이긴다.
         */
        const val PENALTY_PER_DEG = 30.0

        /** 정상을 이만큼(도) 넘게 옮기지 않는다 — 넘으면 다른 봉우리로 보는 게 맞다 */
        const val MAX_SHIFT_DEG = 4.0

        /** 관측자와 너무 가까우면 각도가 폭발하므로 하한을 둔다 */
        const val MIN_OBSERVER_DIST_M = 300.0
    }
}
