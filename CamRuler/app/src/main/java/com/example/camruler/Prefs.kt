package com.example.camruler

import android.content.Context

/** 설정 저장 (SharedPreferences) */
object Prefs {
    private const val FILE = "camruler"

    private const val K_EYE_H = "eye_height_m"
    private const val K_TILT = "tilt_offset_deg"
    private const val K_FOV_ADJ = "fov_adjust"
    private const val K_IDLE = "idle_timeout_sec"
    private const val K_STIMP = "stimp_feet"
    private const val K_MARGIN = "hole_margin_m"
    private const val K_PRECISE = "precise_slope"
    private const val K_NO_OIS = "disable_stabilization"
    private const val K_BIAS_X = "slope_bias_x"
    private const val K_BIAS_Y = "slope_bias_y"

    private fun sp(c: Context) = c.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /**
     * 공 뒤에 섰을 때 카메라 렌즈가 지면에서 떨어진 높이(m).
     * 거리 측정의 유일한 기준자라 이 값이 틀리면 거리가 그 비율만큼 통째로 틀어진다.
     */
    fun eyeHeightM(c: Context) = sp(c).getFloat(K_EYE_H, 1.50f)
    fun setEyeHeightM(c: Context, v: Float) = sp(c).edit().putFloat(K_EYE_H, v).apply()

    /**
     * 수평 보정(도). 카메라 광축과 기기 몸체가 완전히 나란하지 않아
     * 화면 중앙이 실제 수평보다 조금 위/아래를 볼 때 그 차이를 더해준다.
     */
    fun tiltOffsetDeg(c: Context) = sp(c).getFloat(K_TILT, 0f)
    fun setTiltOffsetDeg(c: Context, v: Float) = sp(c).edit().putFloat(K_TILT, v).apply()

    /** 화각 보정(도). 표시 위치에만 영향을 준다. */
    fun fovAdjustDeg(c: Context) = sp(c).getInt(K_FOV_ADJ, 0)
    fun setFovAdjustDeg(c: Context, v: Int) = sp(c).edit().putInt(K_FOV_ADJ, v).apply()

    /**
     * 이 시간 동안 아무 조작이 없으면 카메라와 센서를 멈추고 대기 모드로 들어간다(초).
     * 0 이면 대기 모드를 쓰지 않는다.
     */
    fun idleTimeoutSec(c: Context) = sp(c).getInt(K_IDLE, 60)
    fun setIdleTimeoutSec(c: Context, v: Int) = sp(c).edit().putInt(K_IDLE, v).apply()

    /**
     * 그린 빠르기(스팀프 지수, 피트). 국내 코스는 보통 8~10, 대회 세팅이 11~12 다.
     * 빠른 그린일수록 같은 경사에서 더 많이 휜다.
     */
    fun stimpFeet(c: Context) = sp(c).getFloat(K_STIMP, 9.0f)
    fun setStimpFeet(c: Context, v: Float) = sp(c).edit().putFloat(K_STIMP, v).apply()

    /** 홀이 없었다면 지나쳐 굴렀을 거리(m). 세기의 기준이다. */
    fun holeMarginM(c: Context) = sp(c).getFloat(K_MARGIN, 0.35f)
    fun setHoleMarginM(c: Context, v: Float) = sp(c).edit().putFloat(K_MARGIN, v).apply()

    /**
     * 조준 중 손떨림 보정(OIS·EIS)을 끌지.
     *
     * OIS 는 렌즈를 물리적으로 움직여 광축을 흔들림 반대로 꺾는 장치라, "화면 중앙이 광축이고
     * 그 기울기가 기기의 기울기"라는 이 앱의 가정을 깨뜨린다. 끄면 각도가 정확해지는 대신
     * 화면이 더 떨려 보인다. 10배로 조준하기 힘들면 되돌릴 수 있게 설정으로 뺐다.
     */
    fun disableStabilization(c: Context) = sp(c).getBoolean(K_NO_OIS, true)
    fun setDisableStabilization(c: Context, v: Boolean) =
        sp(c).edit().putBoolean(K_NO_OIS, v).apply()

    /**
     * 경사를 180° 돌려 두 번 재서 구할지.
     *
     * 켜면 기기가 얼마나 기울어 있든 그 자리에서 상쇄되므로 저장해 둔 눕힘 0점이 필요 없다.
     * 재는 김에 0점도 새로 갱신해 둔다. 대신 한 번 더 내려놓아야 한다.
     */
    fun preciseSlope(c: Context) = sp(c).getBoolean(K_PRECISE, true)
    fun setPreciseSlope(c: Context, v: Boolean) = sp(c).edit().putBoolean(K_PRECISE, v).apply()

    /**
     * 폰을 눕혔을 때 기기 자체가 기울어 있는 정도(경사값).
     * 카메라가 튀어나온 기종은 바닥에 그냥 놓으면 렌즈에 걸려 기울어지므로 빼 줘야 한다.
     */
    fun slopeBias(c: Context): GreenSlope.Bias = GreenSlope.Bias(
        sp(c).getFloat(K_BIAS_X, 0f).toDouble(),
        sp(c).getFloat(K_BIAS_Y, 0f).toDouble()
    )

    fun setSlopeBias(c: Context, x: Double, y: Double) =
        sp(c).edit().putFloat(K_BIAS_X, x.toFloat()).putFloat(K_BIAS_Y, y.toFloat()).apply()
}
