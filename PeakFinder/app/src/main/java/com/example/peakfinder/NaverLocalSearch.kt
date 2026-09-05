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
                val lat = toDegrees(o.optString("mapy")) ?: continue
                val lon = toDegrees(o.optString("mapx")) ?: continue
                out["$name@$lat,$lon"] = Peak(
                    name = name, lat = lat, lon = lon,
                    address = o.optString("roadAddress").ifBlank { o.optString("address") },
                    category = category, source = "naver"
                )
            }
        }
        return out.values.toList()
    }

    /** 네이버 지역검색의 mapx/mapy 는 WGS84 좌표에 10^7 을 곱한 정수다. */
    private fun toDegrees(raw: String): Double? {
        val v = raw.trim().toDoubleOrNull() ?: return null
        val deg = if (v > 1000.0) v / 1e7 else v
        return if (deg in -180.0..180.0 && deg != 0.0) deg else null
    }
}
