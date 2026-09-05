package com.example.peakfinder

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import kotlin.math.atan
import kotlin.math.tan

/**
 * 후면 카메라의 화각(FOV) 계산.
 *
 * 라벨을 정확한 위치에 그리려면 프리뷰 화면이 실제로 몇 도를 담고 있는지 알아야 한다.
 * 센서 물리 크기와 초점거리로 계산하고, 기종 특성으로 어긋나면 설정에서 보정할 수 있다.
 */
object CameraFov {

    /** 화각(도). 센서 좌표계(가로가 긴 방향) 기준 */
    data class Fov(val horizontalDeg: Double, val verticalDeg: Double)

    private val DEFAULT = Fov(66.0, 51.0)   // 일반적인 스마트폰 후면 광각 값

    /**
     * @param outAspect 프리뷰 출력 비율(센서 좌표계 기준 가로/세로). 예: 4:3 → 1.333
     */
    fun backCamera(context: Context, outAspect: Double): Fov {
        val full = sensorFov(context) ?: return cropFov(DEFAULT, outAspect)
        return cropFov(full, outAspect)
    }

    /** 센서 전체 화각 */
    private fun sensorFov(context: Context): Fov? = try {
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = cm.cameraIdList.firstOrNull {
            cm.getCameraCharacteristics(it)
                .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        }
        if (id == null) null else {
            val ch = cm.getCameraCharacteristics(id)
            val phys = ch.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            val focal = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
            if (phys == null || focal == null || focal <= 0f) null else {
                // 물리 크기는 전체 픽셀 배열 기준이므로 실제 사용 영역 비율로 줄인다
                val pixel = ch.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
                val active = ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                var w = phys.width.toDouble()
                var h = phys.height.toDouble()
                if (pixel != null && active != null && pixel.width > 0 && pixel.height > 0) {
                    w *= active.width().toDouble() / pixel.width
                    h *= active.height().toDouble() / pixel.height
                }
                Fov(
                    Math.toDegrees(2 * atan(w / (2 * focal))),
                    Math.toDegrees(2 * atan(h / (2 * focal)))
                )
            }
        }
    } catch (_: Exception) {
        null
    }

    /** 출력 비율에 맞춰 센서가 잘려 나가는 만큼 화각을 줄인다 */
    private fun cropFov(full: Fov, outAspect: Double): Fov {
        if (outAspect <= 0 || !outAspect.isFinite()) return full
        val hw = tan(Math.toRadians(full.horizontalDeg / 2))
        val hh = tan(Math.toRadians(full.verticalDeg / 2))
        val sensorAspect = hw / hh
        return if (outAspect > sensorAspect) {
            // 위아래가 잘림
            Fov(full.horizontalDeg, Math.toDegrees(2 * atan(hw / outAspect)))
        } else {
            // 좌우가 잘림
            Fov(Math.toDegrees(2 * atan(hh * outAspect)), full.verticalDeg)
        }
    }
}
