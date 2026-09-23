package com.example.peakfinder

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.hardware.GeomagneticField
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Range
import android.util.Size
import android.view.Surface
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.util.Locale

/**
 * 후면 카메라 화면 위에 주변 산봉우리 이름을 겹쳐 보여주는 화면.
 *
 * 봉우리 목록은 카카오 장소 검색(필요하면 네이버 지역검색 보완)으로 가져오고,
 * 위치(GPS) + 자세 센서로 화면상의 위치를 계산한다.
 */
class MainActivity : AppCompatActivity(), LocationListener {

    private lateinit var previewView: PreviewView
    private lateinit var overlay: PeakOverlayView
    private lateinit var statusText: TextView
    private lateinit var root: FrameLayout

    private lateinit var tracker: OrientationTracker
    private lateinit var jsSearch: KakaoJsPlaceSearch
    private lateinit var repo: PeakRepository

    private var boundPreview: Preview? = null
    private var boundCamera: androidx.camera.core.Camera? = null

    /** 현재 카메라 줌 배율 — 멀리 있는 산을 확대해 확인하고, 정렬도 그만큼 정밀해진다 */
    private var overlayZoom = 1f
    private var locationManager: LocationManager? = null
    private var lastLocation: Location? = null
    private var peaks: List<Peak> = emptyList()
    private var searching = false

    private var declination = 0.0
    private var declinationBaseLat = Double.NaN
    private var declinationBaseLon = Double.NaN

    private val ui = Handler(Looper.getMainLooper())

    /** 상태줄은 초당 한 번까지만 갱신한다(문자열이 같으면 setText 도 하지 않는다) */
    private var lastStatusAt = 0L
    private var lastStatusText = ""
    private val statusBuilder = StringBuilder(96)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        root = findViewById(R.id.root)
        previewView = findViewById(R.id.preview)
        overlay = findViewById(R.id.overlay)
        statusText = findViewById(R.id.status)

        previewView.scaleType = PreviewView.ScaleType.FILL_CENTER
        // SurfaceView 기반(PERFORMANCE)이 TextureView 보다 전력·지연 모두 유리하다
        previewView.implementationMode = PreviewView.ImplementationMode.PERFORMANCE

        tracker = OrientationTracker(this) { displayRotation() }
        // 센서가 자세를 갱신할 때만 오버레이가 다시 그릴지 판단한다 (주기적 재그리기 없음)
        tracker.onUpdate = {
            overlay.onOrientationChanged()
            updateStatus()
        }
        jsSearch = KakaoJsPlaceSearch(this)
        jsSearch.attachTo(root)
        repo = PeakRepository(this, jsSearch)

        overlay.setTracker(tracker)
        overlay.setFovAdjust(Prefs.fovAdjustDeg(this))
        overlay.setMaxLabels(Prefs.maxLabels(this))
        overlay.setPowerSaving(Prefs.powerSaving(this))
        overlay.setHideOccluded(Prefs.hideOccluded(this))
        overlay.setCalibration(Prefs.headingOffsetDeg(this), Prefs.pitchOffsetDeg(this))
        overlay.onPeakClick = { showPeakDialog(it) }
        // 화면을 끌어 라벨을 실제 봉우리에 맞추면 그 보정값을 기억한다
        overlay.onCalibrationChanged = { heading, pitch ->
            Prefs.setCalibration(this, heading, pitch)
            updateStatus(force = true)
        }

        overlay.setMinElevation(Prefs.minElevationM(this))
        overlay.onAlignTap = { bearingMag, elevDeg -> applyAlign(bearingMag, elevDeg) }
        overlay.onZoomRequest = { applyZoom(it) }

        findViewById<Button>(R.id.btn_align).setOnClickListener {
            if (overlay.aligning) {
                overlay.cancelAlign()
                Toast.makeText(this, "맞추기를 취소했습니다", Toast.LENGTH_SHORT).show()
            } else {
                showAlignMenu()
            }
        }
        findViewById<Button>(R.id.btn_refresh).setOnClickListener { refreshPeaks(force = true) }
        findViewById<Button>(R.id.btn_list).setOnClickListener { showPeakList() }
        findViewById<Button>(R.id.btn_settings).setOnClickListener { showSettings() }

        if (!tracker.available()) {
            Toast.makeText(this, "이 기기에는 방위 센서가 없어 방향을 계산할 수 없습니다", Toast.LENGTH_LONG).show()
        }
        ensurePermissions()
    }

    override fun onResume() {
        super.onResume()
        tracker.start(Prefs.powerSaving(this), Prefs.gyroMode(this))
        overlay.resume()
        if (repo.busy) jsSearch.setIdle(false)   // 화면을 벗어나며 멈춘 검색이 있으면 재개
        updateStatus(force = true)
        if (hasPermissions()) {
            startLocation(slow = lastLocation != null)
            startCamera()
        }
    }

    /** 화면을 벗어나면 센서·GPS·WebView 를 모두 멈춘다 (카메라는 lifecycle 이 자동 해제) */
    override fun onPause() {
        super.onPause()
        tracker.stop()
        overlay.pause()
        overlay.cancelAlign()
        jsSearch.setIdle(true)
        try {
            locationManager?.removeUpdates(this)
        } catch (_: SecurityException) {
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        repo.shutdown()
        jsSearch.destroy()
    }

    // ── 권한 ──

    private val needed = arrayOf(
        Manifest.permission.CAMERA,
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION
    )

    private fun hasPermissions() = needed.all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun ensurePermissions() {
        if (!hasPermissions()) ActivityCompat.requestPermissions(this, needed, 100)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 100) {
            if (hasPermissions()) {
                startCamera()
                startLocation(slow = false)
            } else {
                Toast.makeText(this, "카메라와 위치 권한이 필요합니다", Toast.LENGTH_LONG).show()
            }
        }
    }

    // ── 카메라 ──

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                // 프리뷰 해상도를 낮추면 ISP/GPU 부하와 소모전력이 함께 줄어든다.
                // (라벨 위치 계산은 실제 해상도를 읽어서 하므로 정확도에는 영향이 없다)
                val power = Prefs.powerSaving(this)
                val target = if (power) Size(640, 480) else Size(1280, 720)
                val builder = Preview.Builder()
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setResolutionStrategy(
                                ResolutionStrategy(
                                    target,
                                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                                )
                            )
                            .build()
                    )
                // 절전 모드에서는 카메라 프레임레이트까지 낮춘다(센서/ISP 소모전력 감소)
                if (power) builder.setTargetFrameRate(Range(15, 20))
                val preview = builder.build()
                preview.targetRotation = displayRotation()
                preview.setSurfaceProvider(previewView.surfaceProvider)
                provider.unbindAll()
                boundCamera = null
                boundCamera = provider.bindToLifecycle(
                    this, CameraSelector.DEFAULT_BACK_CAMERA, preview
                )
                boundPreview = preview
                applyZoom(overlayZoom)          // 화면 회전 등으로 다시 묶여도 배율 유지
                scheduleGeometryUpdate(6)
            } catch (e: Exception) {
                Toast.makeText(this, "카메라를 열 수 없습니다: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    /** 프리뷰 해상도는 바인딩 직후엔 아직 정해지지 않을 수 있어 잠시 재시도한다 */
    private fun scheduleGeometryUpdate(retries: Int) {
        val preview = boundPreview ?: return
        if (preview.resolutionInfo != null || retries <= 0) {
            applyPreviewGeometry(preview)
        } else {
            ui.postDelayed({ scheduleGeometryUpdate(retries - 1) }, 300)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        boundPreview?.targetRotation = displayRotation()
        tracker.onDisplayRotationChanged()
        scheduleGeometryUpdate(3)
    }

    /** 프리뷰 해상도/회전으로 화면 기준 화각을 계산해 오버레이에 알려준다 */
    private fun applyPreviewGeometry(preview: Preview) {
        val info = preview.resolutionInfo
        val res = info?.resolution
        val rot = info?.rotationDegrees ?: 90
        val swap = (rot % 180) == 90

        // 센서 좌표계 기준 출력 비율 (가로/세로)
        val sensorAspect = if (res != null && res.height > 0)
            res.width.toDouble() / res.height else 4.0 / 3.0
        val fov = CameraFov.backCamera(this, sensorAspect)

        val imgW = if (res == null) 720 else if (swap) res.height else res.width
        val imgH = if (res == null) 960 else if (swap) res.width else res.height
        val hfov = if (swap) fov.verticalDeg else fov.horizontalDeg
        overlay.setPreviewGeometry(imgW, imgH, hfov)
    }

    /**
     * 두 손가락 확대. 카메라에 배율을 적용하고, 오버레이의 초점거리도 같은 배율로 늘려
     * 라벨이 확대된 영상과 계속 맞도록 한다.
     */
    private fun applyZoom(requested: Float) {
        val camera = boundCamera ?: return
        val state = camera.cameraInfo.zoomState.value
        val min = state?.minZoomRatio ?: 1f
        val max = state?.maxZoomRatio ?: 1f
        val ratio = requested.coerceIn(maxOf(1f, min), maxOf(1f, max))
        overlayZoom = ratio
        camera.cameraControl.setZoomRatio(ratio)
        overlay.setZoomRatio(ratio)
    }

    @Suppress("DEPRECATION")
    private fun displayRotation(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display?.rotation ?: Surface.ROTATION_0
        else windowManager.defaultDisplay.rotation

    // ── 위치 ──
    //
    // GPS 는 이 앱에서 가장 전력을 많이 쓰는 부품이다. 처음엔 빠르게(1초) 받아 위치를 잡고,
    // 쓸만한 정확도의 fix 가 잡히면 긴 주기로 낮춘다. 봉우리 목록은 1km 이상 움직여야
    // 다시 검색하므로 그 사이에는 자주 받을 이유가 없다.

    private var slowLocationMode = false

    private fun startLocation(slow: Boolean) {
        val lm = locationManager ?: (getSystemService(Context.LOCATION_SERVICE) as LocationManager)
        locationManager = lm
        slowLocationMode = slow
        val minTime = if (slow) {
            if (Prefs.powerSaving(this)) 60_000L else 20_000L
        } else 1000L
        val minDist = if (slow) 50f else 0f
        try {
            lm.removeUpdates(this)
            if (lm.allProviders.contains(LocationManager.GPS_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, minTime, minDist, this)
            }
            // 네트워크 위치는 첫 fix 를 빨리 잡기 위한 보조. fix 가 잡히면 끊는다.
            if (!slow && lm.allProviders.contains(LocationManager.NETWORK_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 5000L, 0f, this)
            }
            if (lastLocation == null) {
                // 마지막으로 알려진 위치는 제공자별로 다르다 — 오래되지 않은 것 중 가장 정확한 것
                val now = System.currentTimeMillis()
                val cached = listOfNotNull(
                    lm.getLastKnownLocation(LocationManager.GPS_PROVIDER),
                    lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
                ).filter { now - it.time < CACHED_LOCATION_MAX_AGE_MS && it.hasAccuracy() }
                    .minByOrNull { it.accuracy }
                if (cached != null) onLocationChanged(cached)
            }
        } catch (_: SecurityException) {
        }
    }

    /**
     * 새 위치를 받아들일지 판단한다.
     *
     * 관측자 위치가 틀어지면 **가까운 봉우리일수록 방향이 크게 어긋난다**.
     * (1.8km 앞 봉우리는 내 위치가 1.3km 어긋나면 방위가 34도 돌아간다. 15km 밖 봉우리는 5도뿐)
     * 그래서 "더 최신"이라는 이유로 정확도가 훨씬 나쁜 값(네트워크 위치 ±수 km)이
     * 좋은 GPS fix 를 덮어쓰지 않게 막는다.
     */
    private fun isBetterLocation(new: Location, old: Location?): Boolean {
        if (old == null) return true
        if (new.latitude == 0.0 && new.longitude == 0.0) return false
        val dt = new.time - old.time
        if (dt > STALE_LOCATION_MS) return true     // 기준값이 오래됐으면 새 값을 쓴다
        if (dt < -STALE_LOCATION_MS) return false   // 훨씬 예전 값이면 무시
        if (!new.hasAccuracy()) return false
        if (!old.hasAccuracy()) return true
        val worse = new.accuracy - old.accuracy
        return when {
            worse <= 0f -> true                                    // 더 정확하다
            worse < 50f && dt > 0 -> true                          // 조금 나쁘지만 더 최신
            new.provider == old.provider && dt > 0 && worse < 200f -> true
            else -> false                                          // 훨씬 부정확 → 버린다
        }
    }

    override fun onLocationChanged(location: Location) {
        if (!isBetterLocation(location, lastLocation)) return
        lastLocation = location

        // 편각은 수 km 를 움직여도 거의 변하지 않는다 → 멀리 이동했을 때만 다시 계산
        if (declinationBaseLat.isNaN() ||
            Geo.distanceMeters(declinationBaseLat, declinationBaseLon,
                location.latitude, location.longitude) > 5000.0
        ) {
            declinationBaseLat = location.latitude
            declinationBaseLon = location.longitude
            val field = GeomagneticField(
                location.latitude.toFloat(), location.longitude.toFloat(),
                location.altitude.toFloat(), location.time
            )
            declination = field.declination.toDouble()
            // 이 위치에서 기대되는 지자기 세기(nT → µT). 실측값이 크게 벗어나면 자기 간섭이다.
            tracker.expectedFieldUt = field.fieldStrength / 1000f
        }
        // 봉우리 앙각 계산에는 타원체고가 아니라 해발고도(MSL)가 필요하다
        overlay.setObserver(Elevation.observerMsl(location), effectiveDeclination())

        // 거리/방위는 현재 위치 기준으로 다시 계산
        peaks.forEach {
            it.distanceM = Geo.distanceMeters(location.latitude, location.longitude, it.lat, it.lon)
            it.bearingDeg = Geo.bearingDegrees(location.latitude, location.longitude, it.lat, it.lon)
        }
        overlay.onDistancesChanged()
        updateStatus()

        // 쓸만한 fix 를 잡았으면 GPS 갱신 주기를 늘린다
        if (!slowLocationMode && location.accuracy <= 50f) startLocation(slow = true)

        if (repo.shouldRefresh(location.latitude, location.longitude)) refreshPeaks(force = false)
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {
    }

    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}

    // ── 봉우리 검색 ──

    private fun refreshPeaks(force: Boolean) {
        val loc = lastLocation
        if (loc == null) {
            if (force) Toast.makeText(this, "아직 위치를 확인하지 못했습니다", Toast.LENGTH_SHORT).show()
            return
        }
        if (repo.busy) return
        searching = true
        overlay.setMessage("주변 봉우리 검색 중…")
        updateStatus(force = true)
        repo.refresh(
            loc.latitude, loc.longitude, Elevation.observerMsl(loc),
            onElevations = { updated ->
                // 고도·가림 판정이 채워지면 라벨 내용과 세로 위치를 다시 계산한다
                if (peaks === updated) {
                    // 판정에 쓴 눈높이 고도와 라벨 앙각 계산을 같은 값으로 맞춘다
                    repo.observerEyeM?.let { overlay.setObserver(it, effectiveDeclination()) }
                    overlay.onDistancesChanged()
                    updateStatus(force = true)
                }
            }
        ) { list, note ->
            searching = false
            peaks = list
            overlay.setPeaks(list)
            updateStatus(force = true)
            overlay.setMessage(
                when {
                    note != null && list.isEmpty() -> note
                    list.isEmpty() -> "반경 ${Prefs.radiusM(this) / 1000}km 안에서 봉우리를 찾지 못했습니다"
                    else -> null
                }
            )
            if (force) {
                Toast.makeText(this, "봉우리 ${list.size}곳을 찾았습니다", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // ── 상태 표시 ──

    /**
     * 센서 콜백에서 매번 불리므로 1초에 한 번만 실제로 문자열을 만든다.
     * 내용이 그대로면 setText 도 하지 않는다(레이아웃/재그리기 방지).
     */
    private fun updateStatus(force: Boolean = false) {
        val now = SystemClock.uptimeMillis()
        if (!force && now - lastStatusAt < 1000L) return
        lastStatusAt = now

        val sb = statusBuilder
        sb.setLength(0)
        val loc = lastLocation
        if (loc == null) {
            sb.append("위치 확인 중…")
        } else {
            sb.append(String.format(Locale.KOREA, "%.5f, %.5f", loc.latitude, loc.longitude))
            sb.append(String.format(Locale.KOREA, " (±%.0fm)", loc.accuracy))
            // 위치가 부정확하면 가까운 봉우리의 방향이 크게 어긋난다 — 바로 알 수 있게 알린다
            if (loc.accuracy > POOR_ACCURACY_M) sb.append(" ⚠ 가까운 산 방향 부정확")
        }
        if (tracker.hasData) {
            // 센서값(자북)이 아니라 **보정까지 반영한 진북 기준 방위**를 보여 준다.
            // 화면 가운데가 가리키는 진짜 방위라, 지도·나침반과 바로 비교할 수 있다.
            val az = (tracker.cameraAzimuthDeg + effectiveDeclination() -
                    overlay.headingOffsetDeg + 360.0) % 360.0
            sb.append(String.format(Locale.KOREA, " · %s %.0f°", Geo.compassName(az), az))
        }
        if (searching) {
            sb.append(" · 검색 중")
        } else {
            sb.append(" · 봉우리 ${shownPeaks().size}")
            val hidden = peaks.count { it.visible == false }
            if (hidden > 0) sb.append("(가림 $hidden)")
        }
        val offset = overlay.headingOffsetDeg
        if (kotlin.math.abs(offset) >= 0.5) {
            sb.append(String.format(Locale.KOREA, " · 보정 %+.1f°", offset))
        }
        when {
            tracker.magneticInterference() ->
                sb.append(String.format(
                    Locale.KOREA, " · 자기 간섭(%.0fµT) — 화면을 끌어 맞추세요",
                    tracker.magneticFieldUt
                ))
            tracker.needsCalibration() -> sb.append(" · 나침반 보정 필요(8자 흔들기)")
        }
        val text = sb.toString()
        if (text != lastStatusText) {
            lastStatusText = text
            statusText.text = text
        }
    }

    // ── 방위 맞추기 ──
    //
    // 지자기 센서로는 몇 도 단위 오차를 없앨 수 없다. 그래서 **방위를 이미 아는 대상**을
    // 기준으로 삼는다. 화면에서 그 대상이 실제로 보이는 지점을 누르면, 눌린 좌표를
    // 방향 벡터로 되돌려 "센서가 말하는 방위"와 "진짜 방위"의 차이를 그대로 보정값으로 쓴다.

    /**
     * 실제로 적용할 편각.
     *
     * 회전 벡터 센서가 이미 진북을 주는 기기에서는 편각을 빼면 안 된다
     * (빼면 화면 전체가 편각만큼 통째로 돌아간다).
     */
    private fun effectiveDeclination() = if (Prefs.applyDeclination(this)) declination else 0.0

    /** 맞추기 기준: 진북 기준 방위각(도), 앙각(도, 모르면 null), 이름 */
    private var alignBearingTrue = 0.0
    private var alignElevationDeg: Double? = null
    private var alignLabel = ""

    private fun showAlignMenu() {
        val loc = lastLocation
        val sun = loc?.let { SolarPosition.compute(it.latitude, it.longitude, System.currentTimeMillis()) }

        val sunText = when {
            sun == null -> "태양으로 맞추기 — 위치를 확인한 뒤 쓸 수 있습니다"
            !sun.usable -> String.format(
                Locale.KOREA, "태양으로 맞추기 — 지금은 해가 너무 낮습니다 (고도 %.0f°)", sun.elevationDeg
            )
            else -> String.format(
                Locale.KOREA, "태양으로 맞추기 — 지금 태양은 %s %.0f°, 고도 %.0f°",
                Geo.compassName(sun.azimuthDeg), sun.azimuthDeg, sun.elevationDeg
            )
        }
        val resetText = String.format(
            Locale.KOREA, "보정 지우기 (현재 방위 %+.1f°, 상하 %+.1f°)",
            overlay.headingOffsetDeg, overlay.pitchOffsetDeg
        )

        AlertDialog.Builder(this)
            .setTitle("방위 맞추기")
            .setItems(
                arrayOf("봉우리로 맞추기 — 아는 봉우리가 보이는 곳을 누릅니다", sunText, resetText)
            ) { _, which ->
                when (which) {
                    0 -> showPeakAlignPicker()
                    1 -> startSunAlign(sun)
                    else -> {
                        overlay.setCalibration(0.0, 0.0)
                        Prefs.setCalibration(this, 0.0, 0.0)
                        tracker.resetYawAnchor()
                        updateStatus(force = true)
                        Toast.makeText(this, "방향 보정을 지웠습니다", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("닫기", null)
            .show()
    }

    /** 기준으로 쓸 봉우리 고르기 — 멀고 뚜렷한 봉우리일수록 정확하다 */
    private fun showPeakAlignPicker() {
        val loc = lastLocation
        if (peaks.isEmpty() || loc == null) {
            Toast.makeText(this, "먼저 위치와 봉우리 목록이 필요합니다", Toast.LENGTH_SHORT).show()
            return
        }
        val obs = repo.observerEyeM ?: Elevation.observerMsl(loc)
        val candidates = shownPeaks()
            .sortedByDescending { p ->
                p.elevationM?.let { Geo.elevationAngle(p.distanceM, obs, it) } ?: -1.0
            }
            .take(20)
        val items = candidates.map { p ->
            val ele = p.elevationM
            String.format(
                Locale.KOREA, "%s  %s%s · %s %.0f°",
                p.name,
                if (ele != null) "${ele.toInt()}m · " else "",
                Geo.formatDistance(p.distanceM),
                Geo.compassName(p.bearingDeg), p.bearingDeg
            )
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("기준으로 쓸 봉우리")
            .setItems(items) { _, i ->
                val p = candidates[i]
                val ele = p.elevationM
                alignBearingTrue = p.bearingDeg
                alignElevationDeg = ele?.let {
                    Math.toDegrees(Geo.elevationAngle(p.distanceM, obs, it))
                }
                alignLabel = p.name
                overlay.startAlign("${p.name} 이(가) 실제로 보이는 지점을 누르세요")
                Toast.makeText(
                    this, "${p.name} 정상이 보이는 곳을 화면에서 누르세요", Toast.LENGTH_LONG
                ).show()
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun startSunAlign(sun: SolarPosition.Result?) {
        if (sun == null) {
            Toast.makeText(this, "위치를 먼저 확인해야 합니다", Toast.LENGTH_SHORT).show()
            return
        }
        if (!sun.usable) {
            Toast.makeText(this, "해가 너무 낮거나 져 있어 기준으로 쓸 수 없습니다", Toast.LENGTH_LONG).show()
            return
        }
        alignBearingTrue = sun.azimuthDeg
        alignElevationDeg = sun.elevationDeg
        alignLabel = "태양"
        overlay.startAlign("화면에서 태양이 보이는 지점을 누르세요 (해를 직접 보지 마세요)")
        Toast.makeText(
            this,
            "카메라 화면을 보고 태양 위치를 누르세요. 해를 직접 쳐다보지 마세요.",
            Toast.LENGTH_LONG
        ).show()
    }

    /** 누른 지점의 방향과 기준 대상의 실제 방향 차이를 보정값으로 삼는다 */
    private fun applyAlign(observedBearingMag: Double, observedElevDeg: Double) {
        // 센서는 자북 기준이므로 기준 대상의 진북 방위에서 편각을 빼고 비교한다
        val targetMag = alignBearingTrue - effectiveDeclination()
        val heading = Geo.normalizeDelta(observedBearingMag - targetMag)
        val pitch = alignElevationDeg?.let { observedElevDeg - it } ?: overlay.pitchOffsetDeg

        overlay.setCalibration(heading, pitch)
        // 맞춘 방위를 지자기가 다시 끌어당겨 흐트러뜨리지 않도록 기준점을 고정한다(자이로 모드)
        tracker.freezeYawAnchor()
        Prefs.setCalibration(this, overlay.headingOffsetDeg, overlay.pitchOffsetDeg)
        updateStatus(force = true)

        val applied = overlay.headingOffsetDeg
        val clamped = kotlin.math.abs(applied - heading) > 0.1
        val msg = if (clamped) {
            String.format(
                Locale.KOREA, "%s 기준 보정이 한계(±45°)를 넘어 %+.1f° 까지만 적용했습니다",
                alignLabel, applied
            )
        } else {
            String.format(Locale.KOREA, "%s 기준으로 방위를 %+.1f° 맞췄습니다", alignLabel, applied)
        }
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        diagnoseAfterAlign(applied)
    }

    /**
     * 맞추고 난 보정값을 보면 원인을 알 수 있다.
     *
     * 보정값이 편각과 거의 같다면, 이 기기의 회전 벡터 센서가 이미 진북을 주고 있다는 뜻이다
     * (우리가 편각을 한 번 더 빼서 화면 전체가 그만큼 돌아간 것). 이 경우 편각 보정을 끄면
     * 여기뿐 아니라 **어디서나** 맞는다. 그 밖의 큰 보정값은 주변 자기 왜곡이므로
     * 자이로 우선 모드로 유지하는 편이 낫다.
     */
    private fun diagnoseAfterAlign(appliedOffset: Double) {
        val decl = effectiveDeclination()
        val looksLikeDeclination =
            Prefs.applyDeclination(this) && kotlin.math.abs(decl) > 2.0 &&
                    kotlin.math.abs(Geo.normalizeDelta(appliedOffset - decl)) < 2.5

        if (looksLikeDeclination) {
            AlertDialog.Builder(this)
                .setTitle("편각 보정이 중복된 것 같습니다")
                .setMessage(
                    String.format(
                        Locale.KOREA,
                        "맞춘 보정값(%+.1f°)이 이 지역 편각(%+.1f°)과 거의 같습니다.\n\n" +
                                "이 기기의 방위 센서가 이미 진북을 주고 있어, 앱이 편각을 한 번 더 " +
                                "빼면서 화면 전체가 그만큼 돌아간 것으로 보입니다.\n\n" +
                                "편각 보정을 끄면 지금 자리뿐 아니라 어디서나 맞습니다. 끌까요?",
                        appliedOffset, decl
                    )
                )
                .setPositiveButton("끄고 보정값 지우기") { _, _ ->
                    Prefs.setApplyDeclination(this, false)
                    overlay.setCalibration(0.0, overlay.pitchOffsetDeg)
                    Prefs.setCalibration(this, 0.0, overlay.pitchOffsetDeg)
                    lastLocation?.let {
                        overlay.setObserver(Elevation.observerMsl(it), effectiveDeclination())
                    }
                    updateStatus(force = true)
                    Toast.makeText(this, "편각 보정을 껐습니다", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("그대로 두기", null)
                .show()
            return
        }

        // 자기 왜곡이 원인이면 맞춘 값이 장소를 옮기면 또 틀어진다 → 자이로로 유지하는 편이 낫다
        if (kotlin.math.abs(appliedOffset) >= 5.0 &&
            tracker.gyroModeAvailable() && !Prefs.gyroMode(this)
        ) {
            AlertDialog.Builder(this)
                .setTitle("자이로 우선 모드를 켤까요?")
                .setMessage(
                    "보정값이 큽니다. 주변 자기 왜곡이 원인이면 자리를 옮길 때마다 다시 틀어집니다.\n\n" +
                            "자이로 우선 모드를 켜면 방금 맞춘 방위를 자이로가 그대로 유지합니다."
                )
                .setPositiveButton("켜기") { _, _ ->
                    Prefs.setGyroMode(this, true)
                    tracker.stop()
                    tracker.resetYawAnchor()
                    tracker.start(Prefs.powerSaving(this), true)
                    tracker.freezeYawAnchor()   // 기준점이 잡히는 즉시 고정된다
                    Toast.makeText(this, "자이로 우선 모드를 켰습니다", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("아니요", null)
                .show()
        }
    }

    // ── 다이얼로그 ──

    private fun showPeakDialog(peak: Peak) {
        val info = buildString {
            append(peak.name).append("\n\n")
            val ele = peak.elevationM
            if (ele != null) {
                append("높이: ").append(ele.toInt()).append("m")
                append(if (peak.elevationSource == "DEM") " (DEM 추정)" else " (표)").append("\n")
            }
            when (peak.visible) {
                true -> append("시야: 보임\n")
                false -> append("시야: 앞 능선에 가려짐\n")
                null -> {}
            }
            if (peak.summitShiftM > 20) {
                append("정상 보정: 검색 좌표에서 ")
                    .append(Geo.formatDistance(peak.summitShiftM)).append(" 이동\n")
            }
            append("거리: ").append(Geo.formatDistance(peak.distanceM)).append("\n")
            append("방위: ").append(Geo.compassName(peak.bearingDeg))
                .append(String.format(Locale.KOREA, " (%.0f°)", peak.bearingDeg)).append("\n")
            if (peak.address.isNotBlank()) append("주소: ").append(peak.address).append("\n")
            if (peak.category.isNotBlank()) append("분류: ").append(peak.category).append("\n")
            append("출처: ").append(if (peak.source == "naver") "네이버 지역검색" else "카카오 장소검색")
        }
        // 설정에서 고른 지도를 기본(오른쪽) 버튼으로 둔다
        val preferNaver = Prefs.mapProvider(this) == "naver"
        AlertDialog.Builder(this)
            .setTitle(peak.name)
            .setMessage(info)
            .setPositiveButton(if (preferNaver) "네이버 지도" else "카카오맵") { _, _ ->
                MapLinks.open(this, peak, if (preferNaver) "naver" else "kakao")
            }
            .setNeutralButton(if (preferNaver) "카카오맵" else "네이버 지도") { _, _ ->
                MapLinks.open(this, peak, if (preferNaver) "kakao" else "naver")
            }
            .setNegativeButton("닫기", null)
            .show()
    }

    /** 화면에 그리는 것과 같은 기준(최소 높이)으로 걸러진 목록 */
    private fun shownPeaks(): List<Peak> {
        val minEle = Prefs.minElevationM(this).toDouble()
        return peaks.filter { p ->
            val ele = p.elevationM
            ele == null || ele >= minEle
        }
    }

    private fun showPeakList() {
        val list = shownPeaks()
        if (list.isEmpty()) {
            Toast.makeText(this, "표시할 봉우리가 없습니다", Toast.LENGTH_SHORT).show()
            return
        }
        val items = list.map {
            val ele = it.elevationM
            String.format(
                Locale.KOREA, "%s  %s%s · %s",
                it.name,
                if (ele != null) "${ele.toInt()}m · " else "",
                Geo.formatDistance(it.distanceM), Geo.compassName(it.bearingDeg)
            )
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("주변 봉우리 ${list.size}곳")
            .setItems(items) { _, which -> showPeakDialog(list[which]) }
            .setNegativeButton("닫기", null)
            .show()
    }

    private fun showSettings() {
        val view = layoutInflater.inflate(R.layout.dialog_settings, null)
        val radiusGroup = view.findViewById<RadioGroup>(R.id.rg_radius)
        val distGroup = view.findViewById<RadioGroup>(R.id.rg_distance)
        val mapGroup = view.findViewById<RadioGroup>(R.id.rg_map)
        val fovBar = view.findViewById<SeekBar>(R.id.sb_fov)
        val fovLabel = view.findViewById<TextView>(R.id.tv_fov)
        val powerBox = view.findViewById<CheckBox>(R.id.cb_power)
        powerBox.isChecked = Prefs.powerSaving(this)
        val declBox = view.findViewById<CheckBox>(R.id.cb_decl)
        declBox.isChecked = Prefs.applyDeclination(this)
        val gyroBox = view.findViewById<CheckBox>(R.id.cb_gyro)
        gyroBox.isChecked = Prefs.gyroMode(this)
        if (!tracker.gyroModeAvailable()) {
            gyroBox.isEnabled = false
            view.findViewById<TextView>(R.id.tv_gyro_desc).append("\n(이 기기에는 자이로 센서가 없습니다)")
        }
        val demBox = view.findViewById<CheckBox>(R.id.cb_dem)
        demBox.isChecked = Prefs.useDemElevation(this)
        val occlusionBox = view.findViewById<CheckBox>(R.id.cb_occlusion)
        val hideOccludedBox = view.findViewById<CheckBox>(R.id.cb_hide_occluded)
        occlusionBox.isChecked = Prefs.occlusionCheck(this)
        hideOccludedBox.isChecked = Prefs.hideOccluded(this)
        hideOccludedBox.isEnabled = occlusionBox.isChecked
        occlusionBox.setOnCheckedChangeListener { _, checked ->
            hideOccludedBox.isEnabled = checked
        }
        if (repo.hasHeightTable()) {
            view.findViewById<TextView>(R.id.tv_dem_desc).append(
                "\n\n앱에 들어 있는 봉우리 표(assets/peaks_kr.csv)를 검색·높이·정상 위치에 " +
                        "우선 사용합니다. 기본 제공 데이터 © OpenStreetMap contributors (ODbL)."
            )
        }

        fun checkByValue(group: RadioGroup, meters: Int) {
            for (i in 0 until group.childCount) {
                val rb = group.getChildAt(i) as RadioButton
                if (rb.tag?.toString()?.toIntOrNull() == meters) rb.isChecked = true
            }
        }
        val minEleGroup = view.findViewById<RadioGroup>(R.id.rg_min_ele)
        checkByValue(radiusGroup, Prefs.radiusM(this))
        checkByValue(distGroup, Prefs.maxDistanceM(this))
        checkByValue(minEleGroup, Prefs.minElevationM(this))
        mapGroup.check(if (Prefs.mapProvider(this) == "naver") R.id.rb_map_naver else R.id.rb_map_kakao)

        val adj = Prefs.fovAdjustDeg(this)
        fovBar.max = 40
        fovBar.progress = adj + 20
        fovLabel.text = "화각 보정: ${adj}°"
        fovBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                fovLabel.text = "화각 보정: ${p - 20}°"
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        AlertDialog.Builder(this)
            .setTitle("설정")
            .setView(view)
            .setNeutralButton("방향 보정 초기화") { _, _ ->
                overlay.setCalibration(0.0, 0.0)
                Prefs.setCalibration(this, 0.0, 0.0)
                tracker.resetYawAnchor()
                updateStatus(force = true)
                Toast.makeText(this, "방향 보정을 지웠습니다", Toast.LENGTH_SHORT).show()
            }
            .setPositiveButton("적용") { _, _ ->
                fun valueOf(group: RadioGroup, fallback: Int): Int {
                    val rb = view.findViewById<RadioButton>(group.checkedRadioButtonId)
                    return rb?.tag?.toString()?.toIntOrNull() ?: fallback
                }
                Prefs.setRadiusM(this, valueOf(radiusGroup, 20000))
                Prefs.setMaxDistanceM(this, valueOf(distGroup, 20000))
                val minEle = valueOf(minEleGroup, 150)
                Prefs.setMinElevationM(this, minEle)
                overlay.setMinElevation(minEle)
                Prefs.setMapProvider(
                    this,
                    if (mapGroup.checkedRadioButtonId == R.id.rb_map_naver) "naver" else "kakao"
                )
                Prefs.setFovAdjustDeg(this, fovBar.progress - 20)
                overlay.setFovAdjust(fovBar.progress - 20)
                Prefs.setUseDemElevation(this, demBox.isChecked)
                Prefs.setOcclusionCheck(this, occlusionBox.isChecked)
                Prefs.setHideOccluded(this, hideOccludedBox.isChecked)
                overlay.setHideOccluded(hideOccludedBox.isChecked)
                if (!occlusionBox.isChecked) {
                    peaks.forEach { it.visible = null }      // 판정 결과 표시를 지운다
                    overlay.onDistancesChanged()
                }

                if (declBox.isChecked != Prefs.applyDeclination(this)) {
                    Prefs.setApplyDeclination(this, declBox.isChecked)
                    lastLocation?.let {
                        overlay.setObserver(Elevation.observerMsl(it), effectiveDeclination())
                    }
                    updateStatus(force = true)
                }

                // 절전 / 자이로 모드가 바뀌면 센서·카메라·GPS 설정을 다시 적용
                val power = powerBox.isChecked
                val gyro = gyroBox.isChecked
                val powerChanged = power != Prefs.powerSaving(this)
                val gyroChanged = gyro != Prefs.gyroMode(this)
                if (powerChanged || gyroChanged) {
                    Prefs.setPowerSaving(this, power)
                    Prefs.setGyroMode(this, gyro)
                    overlay.setPowerSaving(power)
                    tracker.stop()
                    tracker.resetYawAnchor()
                    tracker.start(power, gyro)
                    if (powerChanged && hasPermissions()) {
                        startCamera()
                        startLocation(slow = slowLocationMode)
                    }
                }
                refreshPeaks(force = true)
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private companion object {
        /** 이보다 오래된 기준 위치는 정확도와 상관없이 새 값으로 바꾼다 */
        const val STALE_LOCATION_MS = 60_000L

        /** 캐시된 마지막 위치를 쓸 수 있는 최대 나이 (10분) */
        const val CACHED_LOCATION_MAX_AGE_MS = 10 * 60_000L

        /** 이보다 부정확하면 가까운 봉우리 방향을 믿을 수 없다고 알린다 */
        const val POOR_ACCURACY_M = 100f
    }
}
