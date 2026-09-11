package com.example.peakfinder

import android.net.Uri
import org.json.JSONObject
import java.util.Locale

/**
 * 카카오 로컬 REST API 로 주변 봉우리를 검색한다.
 * MapKeys.KAKAO_REST_KEY 가 비어 있으면 사용하지 않는다(대신 KakaoJsPlaceSearch 사용).
 */
object KakaoRestPlaceSearch {

    private const val KEYWORD_URL = "https://dapi.kakao.com/v2/local/search/keyword.json"
    private const val CATEGORY_URL = "https://dapi.kakao.com/v2/local/search/category.json"

    private val KEYWORDS = listOf("산", "봉", "봉우리", "고개")
    private val MAIN_KEYWORDS = listOf("산", "봉우리")

    fun available() = MapKeys.KAKAO_REST_KEY.isNotBlank()

    /** 백그라운드 스레드에서 호출. */
    fun search(lat: Double, lon: Double, radiusM: Int): List<Peak> {
        if (!available()) return emptyList()
        val header = mapOf("Authorization" to "KakaoAK ${MapKeys.KAKAO_REST_KEY}")
        val out = LinkedHashMap<String, Peak>()

        fun collect(base: String, param: String, value: String, sort: String = "distance") {
            for (page in 1..3) {
                val url = Uri.parse(base).buildUpon()
                    .appendQueryParameter(param, value)
                    .appendQueryParameter("x", String.format(Locale.US, "%.7f", lon))
                    .appendQueryParameter("y", String.format(Locale.US, "%.7f", lat))
                    .appendQueryParameter("radius", radiusM.coerceAtMost(20000).toString())
                    .appendQueryParameter("sort", sort)
                    .appendQueryParameter("size", "15")
                    .appendQueryParameter("page", page.toString())
                    .build().toString()
                val body = Http.get(url, header) ?: return
                val obj = try { JSONObject(body) } catch (_: Exception) { return }
                val docs = obj.optJSONArray("documents") ?: return
                for (i in 0 until docs.length()) {
                    val d = docs.optJSONObject(i) ?: continue
                    val name = d.optString("place_name")
                    val category = d.optString("category_name")
                    if (!PeakFilter.accept(name, category)) continue
                    val plon = d.optString("x").toDoubleOrNull() ?: continue
                    val plat = d.optString("y").toDoubleOrNull() ?: continue
                    val key = "$name@${String.format(Locale.US, "%.4f,%.4f", plat, plon)}"
                    out[key] = Peak(
                        name = name, lat = plat, lon = plon,
                        address = d.optString("road_address_name").ifBlank { d.optString("address_name") },
                        category = category, source = "kakao"
                    )
                }
                val meta = obj.optJSONObject("meta")
                if (meta == null || meta.optBoolean("is_end", true)) return
            }
        }

        KEYWORDS.forEach { collect(KEYWORD_URL, "query", it) }
        // 거리순만 쓰면 가까운 작은 봉우리들이 45건(3페이지)을 채워 멀리 있는 큰 산이 잘린다.
        // 정확도순으로도 훑어 이름난 산이 빠지지 않게 한다.
        MAIN_KEYWORDS.forEach { collect(KEYWORD_URL, "query", it, sort = "accuracy") }
        collect(CATEGORY_URL, "category_group_code", "AT4")   // 관광명소
        return out.values.toList()
    }
}
