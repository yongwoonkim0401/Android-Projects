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
    private const val K_HEADING_OFF = "heading_offset"
    private const val K_PITCH_OFF = "pitch_offset"
    private const val K_GYRO_MODE = "gyro_mode"
    private const val K_MIN_ELEV = "min_elevation_m"
    private const val K_APPLY_DECL = "apply_declination"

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

    /**
     * 사용자가 화면을 끌어 맞춘 방향 보정(도).
     * 지자기 오차는 기기·장소마다 달라 자동으로 다 잡히지 않으므로 수동 값을 기억한다.
     */
    fun headingOffsetDeg(c: Context) = sp(c).getFloat(K_HEADING_OFF, 0f).toDouble()
    fun pitchOffsetDeg(c: Context) = sp(c).getFloat(K_PITCH_OFF, 0f).toDouble()
    fun setCalibration(c: Context, headingDeg: Double, pitchDeg: Double) =
        sp(c).edit()
            .putFloat(K_HEADING_OFF, headingDeg.toFloat())
            .putFloat(K_PITCH_OFF, pitchDeg.toFloat())
            .apply()

    /**
     * 편각(자북↔진북) 보정을 적용할지.
     *
     * 안드로이드 문서상 회전 벡터 센서의 방위는 **자북** 기준이라 편각을 빼야 하지만,
     * 일부 기기는 HAL 에서 이미 편각을 반영해 **진북**을 준다. 그런 기기에서는
     * 편각을 또 빼는 셈이라 화면 전체가 편각만큼(한국 약 8도) 통째로 돌아간다.
     */
    fun applyDeclination(c: Context) = sp(c).getBoolean(K_APPLY_DECL, true)
    fun setApplyDeclination(c: Context, v: Boolean) =
        sp(c).edit().putBoolean(K_APPLY_DECL, v).apply()

    /** 자이로 우선 모드 — 순간 방위는 자이로로, 지자기는 기준점만 천천히 보정 */
    fun gyroMode(c: Context) = sp(c).getBoolean(K_GYRO_MODE, false)
    fun setGyroMode(c: Context, v: Boolean) = sp(c).edit().putBoolean(K_GYRO_MODE, v).apply()

    /**
     * 표시할 최소 해발고도(m). 이보다 낮은 봉우리는 그리지 않는다.
     * 표에는 동네 뒷동산까지 들어 있어 걸러내지 않으면 화면이 낮은 언덕 이름으로 찬다.
     */
    fun minElevationM(c: Context) = sp(c).getInt(K_MIN_ELEV, 150)
    fun setMinElevationM(c: Context, v: Int) = sp(c).edit().putInt(K_MIN_ELEV, v).apply()
}
