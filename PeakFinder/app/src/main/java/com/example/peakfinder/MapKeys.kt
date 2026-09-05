package com.example.peakfinder

/**
 * 지도/장소 API 키.
 *
 * 카카오·네이버 JS 키는 GpsToggleWidget 프로젝트의 MapKeys.kt 에서 가져온 값이다.
 * (카카오 개발자 콘솔 / NCP 콘솔에 https://localhost 도메인이 등록되어 있어야 동작한다)
 *
 * - KAKAO_JS_KEY   : 카카오 지도 JavaScript 키. 봉우리 검색(Places 라이브러리)에 사용한다.
 * - KAKAO_REST_KEY : (선택) 카카오 REST API 키. 값이 있으면 WebView 없이 로컬 REST API로
 *                    직접 검색한다. developers.kakao.com → 내 애플리케이션 → 앱 키 → REST API 키.
 * - NAVER_CLIENT_ID: 네이버 클라우드 Maps Web Dynamic Map 키. 지도 보기(웹 지도)에 사용한다.
 * - NAVER_SEARCH_* : (선택) 네이버 개발자센터(developers.naver.com) 검색 API 키.
 *                    값이 있으면 지역 검색으로 카카오 결과에 없는 봉우리를 보완한다.
 */
object MapKeys {
    const val KAKAO_JS_KEY = "5fdf03fcef72bca6b01648ef2d1dddca"
    const val KAKAO_REST_KEY = ""

    const val NAVER_CLIENT_ID = "mtc8y6x8n8"
    const val NAVER_SEARCH_CLIENT_ID = ""
    const val NAVER_SEARCH_CLIENT_SECRET = ""
}
