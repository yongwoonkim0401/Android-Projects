package com.example.peakfinder

import android.content.Context

/** 설정 저장 (SharedPreferences) */
object Prefs {
    private const val FILE = "peakfinder"

    private const val K_RADIUS = "radius_m"
    private const val K_MAX_DIST = "max_dist_m"
    private const val K_FOV_ADJ = "fov_adjust"
    private const val K_MAP = "map_provider"
    private const val K_MAX_LABELS = "max_labels"
    private const val K_POWER_SAVING = "power_saving"
    private const val K_DEM_ELEV = "dem_elevation"
    private const val K_OCCLUSION = "occlusion_check"
    private const val K_HIDE_OCCLUDED = "hide_occluded"

    private fun sp(c: Context) = c.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** 검색 반경(m). 카카오 로컬 API 최대치가 20km 이다. */
    fun radiusM(c: Context) = sp(c).getInt(K_RADIUS, 20000)
    fun setRadiusM(c: Context, v: Int) = sp(c).edit().putInt(K_RADIUS, v).apply()

    /** 화면에 표시할 최대 거리(m) */
    fun maxDistanceM(c: Context) = sp(c).getInt(K_MAX_DIST, 20000)
    fun setMaxDistanceM(c: Context, v: Int) = sp(c).edit().putInt(K_MAX_DIST, v).apply()

    /** 화각 보정(도). 실제 카메라 화각과 계산값이 어긋날 때 사용자가 조정한다. */
    fun fovAdjustDeg(c: Context) = sp(c).getInt(K_FOV_ADJ, 0)
    fun setFovAdjustDeg(c: Context, v: Int) = sp(c).edit().putInt(K_FOV_ADJ, v).apply()

    /** 라벨을 눌렀을 때 열 지도: "kakao" | "naver" */
    fun mapProvider(c: Context): String = sp(c).getString(K_MAP, "kakao") ?: "kakao"
    fun setMapProvider(c: Context, v: String) = sp(c).edit().putString(K_MAP, v).apply()

    /** 동시에 표시할 최대 라벨 수 */
    fun maxLabels(c: Context) = sp(c).getInt(K_MAX_LABELS, 40)
    fun setMaxLabels(c: Context, v: Int) = sp(c).edit().putInt(K_MAX_LABELS, v).apply()

    /**
     * 절전 모드.
     * 저전력 방위 센서(10Hz) + 최대 15fps 재그리기 + 프리뷰 640x480 + GPS 60초 주기.
     */
    fun powerSaving(c: Context) = sp(c).getBoolean(K_POWER_SAVING, false)
    fun setPowerSaving(c: Context, v: Boolean) =
        sp(c).edit().putBoolean(K_POWER_SAVING, v).apply()

    /**
     * 봉우리 고도를 DEM 고도 API(OpenTopoData)로 조회할지.
     * 끄면 assets/peaks_kr.csv 표와 캐시에 있는 고도만 쓴다(네트워크 사용 없음).
     */
    fun useDemElevation(c: Context) = sp(c).getBoolean(K_DEM_ELEV, true)
    fun setUseDemElevation(c: Context, v: Boolean) =
        sp(c).edit().putBoolean(K_DEM_ELEV, v).apply()

    /** 앞 능선에 가린 봉우리인지 지형 단면으로 판정할지 (DEM 조회가 켜져 있어야 동작) */
    fun occlusionCheck(c: Context) = sp(c).getBoolean(K_OCCLUSION, true)
    fun setOcclusionCheck(c: Context, v: Boolean) =
        sp(c).edit().putBoolean(K_OCCLUSION, v).apply()

    /** 가려진 봉우리를 아예 숨길지(true), 흐리게 표시할지(false) */
    fun hideOccluded(c: Context) = sp(c).getBoolean(K_HIDE_OCCLUDED, false)
    fun setHideOccluded(c: Context, v: Boolean) =
        sp(c).edit().putBoolean(K_HIDE_OCCLUDED, v).apply()
}
