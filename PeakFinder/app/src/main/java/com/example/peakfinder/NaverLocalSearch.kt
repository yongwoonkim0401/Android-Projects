package com.example.peakfinder

import android.net.Uri
import org.json.JSONObject

/**
 * 네이버 지역 검색 API 보완 검색.
 *
 * 네이버 검색 API 는 반경 검색을 지원하지 않고 한 번에 최대 5건만 돌려주므로,
 * 카카오 결과를 "보완"하는 용도로만 쓴다. (예: "가평군 산" 으로 지역명 기반 조회)
 * developers.naver.com 에서 발급한 검색 API 키가 MapKeys 에 있을 때만 동작한다.
 */
object NaverLocalSearch {

    private const val URL = "https://openapi.naver.com/v1/search/local.json"

    fun available() =
        MapKeys.NAVER_SEARCH_CLIENT_ID.isNotBlank() && MapKeys.NAVER_SEARCH_CLIENT_SECRET.isNotBlank()

    /** 백그라운드 스레드에서 호출. region 예: "경기도 가평군" */
    fun searchPeaks(region: String): List<Peak> {
        if (!available() || region.isBlank()) return emptyList()
        val header = mapOf(
            "X-Naver-Client-Id" to MapKeys.NAVER_SEARCH_CLIENT_ID,
            "X-Naver-Client-Secret" to MapKeys.NAVER_SEARCH_CLIENT_SECRET
        )
        val out = LinkedHashMap<String, Peak>()
        for (kw in listOf("산", "봉우리", "등산")) {
            val url = Uri.parse(URL).buildUpon()
                .appendQueryParameter("query", "$region $kw")
                .appendQueryParameter("display", "5")
                .appendQueryParameter("sort", "random")
                .build().toString()
            val body = Http.get(url, header) ?: continue
            val items = try { JSONObject(body).optJSONArray("items") } catch (_: Exception) { null } ?: continue
            for (i in 0 until items.length()) {
                val o = items.optJSONObject(i) ?: continue
                val name = PeakFilter.stripTags(o.optString("title"))
                val category = o.optString("category")
                if (!PeakFilter.accept(name, category)) continue
                val lat = toDegrees(o.optString("mapy"), isLat = true) ?: continue
                val lon = toDegrees(o.optString("mapx"), isLat = false) ?: continue
                out["$name@$lat,$lon"] = Peak(
                    name = name, lat = lat, lon = lon,
                    address = o.optString("roadAddress").ifBlank { o.optString("address") },
                    category = category, source = "naver"
                )
            }
        }
        return out.values.toList()
    }

    /**
     * 네이버 지역검색의 mapx/mapy 좌표 변환.
     *
     * 현재 API 는 WGS84 좌표에 10^7 을 곱한 정수를 준다(예: 경도 127.0 → 1270000000).
     * 다만 예전에는 카텍(TM128) 좌표를 주던 시절이 있어서, 값의 크기만 보고 나누면
     * 엉뚱한 좌표가 만들어질 수 있다. 그래서 변환 후 한반도 범위에 들어올 때만 받아들이고,
     * 알 수 없는 형식은 그냥 버린다(잘못된 위치에 마커를 찍는 것보다 낫다).
     */
    private fun toDegrees(raw: String, isLat: Boolean): Double? {
        val v = raw.trim().toDoubleOrNull() ?: return null
        val deg = when {
            v > 1e8 -> v / 1e7          // WGS84 × 10^7
            v in 30.0..145.0 -> v       // 이미 도 단위
            else -> return null         // 카텍(TM128) 등 — 변환하지 않는다
        }
        val range = if (isLat) 32.0..39.5 else 124.0..132.5
        return if (deg in range) deg else null
    }
}
