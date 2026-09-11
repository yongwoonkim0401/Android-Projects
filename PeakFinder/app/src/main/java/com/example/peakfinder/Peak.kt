package com.example.peakfinder

/**
 * 카메라 화면에 표시할 산/봉우리 한 개.
 *
 * 카카오/네이버 장소 API는 봉우리의 "고도"를 제공하지 않으므로 elevationM 은
 * [ElevationResolver] 가 나중에 채운다(표/캐시/DEM API). 끝내 못 채우면 null 로 남고,
 * 그때는 라벨을 수평선(앙각 0도) 위치에 그린다.
 */
data class Peak(
    val name: String,
    /**
     * 봉우리 위치.
     *
     * 처음에는 장소 검색이 준 대표 좌표(산 입구나 산 중심일 수 있다)지만,
     * [ElevationResolver] 가 표/DEM 으로 실제 정상을 찾으면 그 좌표로 옮겨진다.
     * 그래야 마커가 영상 속 진짜 정상 위에 놓인다.
     */
    var lat: Double,
    var lon: Double,
    val address: String = "",
    val category: String = "",
    val source: String = "",             // "kakao" | "naver"
    var elevationM: Double? = null,      // 해발고도(m)
    var elevationSource: String = "",    // "표" | "DEM"
    var summitShiftM: Double = 0.0,      // 대표 좌표에서 정상까지 옮긴 거리(m)
    var visible: Boolean? = null,        // 가림 판정 결과 (null = 미판정)
    var distanceM: Double = 0.0,         // 현재 위치 기준 (갱신됨)
    var bearingDeg: Double = 0.0         // 진북 기준 방위각 (갱신됨)
)

/** 장소 검색 결과에서 "산봉우리"만 걸러내기 위한 규칙. */
object PeakFilter {

    /** 이름에 들어가면 봉우리가 아닌 것으로 보는 단어들 */
    private val BLACKLIST = listOf(
        "산업", "산부인과", "산악회", "산악", "등산로", "등산", "산장", "산악관", "약수터",
        "주차장", "휴게소", "매표소", "탐방지원센터", "대피소", "야영장", "캠핑", "펜션",
        "식당", "가든", "마을", "아파트", "학교", "교회", "사찰입구", "정류장", "터널",
        "체육관", "공원관리", "박물관", "미술관", "산림욕장", "자연휴양림", "케이블카",
        "산악자전거", "리조트", "스키장", "골프", "농원", "농장", "부동산", "산후조리원"
    )

    /** 봉우리스러운 이름 (…산 / …봉 / …악 / …대 / …령 / …치 / …고개 / …덕) */
    private val NAME_RE = Regex(".*(산|봉|악|대|령|치|재|고개|덕|봉우리|정상)$")

    /** 카카오 category_name 의 마지막 분류가 '산' 이면 확실한 봉우리 */
    fun accept(name: String, category: String): Boolean {
        val n = name.trim()
        if (n.isEmpty()) return false
        if (BLACKLIST.any { n.contains(it) }) return false

        val leaf = category.split(">").lastOrNull()?.trim() ?: ""
        if (leaf == "산" || leaf == "산봉우리" || leaf.endsWith("산")) return true

        // 관광/명소 분류이면서 이름이 봉우리 형태인 경우까지 허용
        val touristy = category.contains("관광") || category.contains("명소") ||
                category.contains("여행") || category.isEmpty()
        return touristy && NAME_RE.matches(n)
    }

    /** 네이버 검색 결과 title 의 <b> 태그 제거 */
    fun stripTags(s: String): String =
        s.replace(Regex("<[^>]*>"), "")
            .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
            .replace("&quot;", "\"").replace("&#39;", "'").trim()
}
