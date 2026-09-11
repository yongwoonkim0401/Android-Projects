package com.example.fakegps

import android.Manifest
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.MotionEvent
import android.view.animation.LinearInterpolator
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.example.fakegps.databinding.ActivityMainBinding
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import org.json.JSONObject
import org.osmdroid.config.Configuration
import org.osmdroid.events.MapListener
import org.osmdroid.events.MapEventsReceiver
import org.osmdroid.events.ScrollEvent
import org.osmdroid.events.ZoomEvent
import org.osmdroid.tileprovider.tilesource.XYTileSource
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.MapEventsOverlay
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Overlay
import org.osmdroid.views.overlay.Polyline
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var map: MapView
    private lateinit var locationManager: LocationManager
    private lateinit var fusedClient: FusedLocationProviderClient

    private var userHasInteracted = false

    /** Drag mode (left button): panning the map moves the fake location. */
    private var dragActive = false

    /** Mock injection runs whenever either mode is on; the two are otherwise independent. */
    private val injecting: Boolean get() = dragActive || routeActive

    // Desired fake state (mirrored to the service, also used for the map/UI)
    private var currentPoint: GeoPoint? = null
    private var bearing: Float = 0f
    private var speedMps: Float = 0f
    private var moving = false
    private var userTouching = false
    private var movedWhileTouching = false
    private var lastCenter: GeoPoint? = null
    private var lastMoveTimeMs = 0L

    // ---- Route (auto-move through the tapped waypoints at a set speed) -----

    /** "경로 지정" is active: every map tap appends a waypoint. Ends when Auto starts. */
    private var picking = false
    private val waypoints = mutableListOf<GeoPoint>()
    private val waypointMarkers = mutableListOf<Marker>()
    private var routePolyline: List<GeoPoint>? = null
    private var routeLineOverlay: Polyline? = null
    private var routeEnd: GeoPoint? = null  // where the running path actually ends
    private var routeActive = false
    private var routeSpeedKmh = 20
    private var routeFetchPending = false
    private var routeFetchSeq = 0           // only the newest fetch may apply its result
    private var activeRoutePath: List<GeoPoint>? = null
    private var mapPanAnimator: ValueAnimator? = null

    private var mockPrompted = false
    private var startupListener: LocationListener? = null

    // ---- Foreground mock-location service ---------------------------------

    private var mockService: MockLocationService? = null
    private var serviceStarted = false
    private var bound = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val svc = (service as MockLocationService.LocalBinder).service
            mockService = svc
            svc.onPush = { p, brng, mv -> runOnUiThread { onServicePush(p, brng, mv) } }
            svc.onError = { runOnUiThread { maybeShowMockDialog() } }

            // Binding is async: a route started before it completed still needs handing over.
            val pending = activeRoutePath
            if (routeActive && pending != null) {
                svc.updateRoute(pending, speedMps)
                updateStatus()
                return
            }

            val svcPoint = svc.currentPoint()
            if (svcPoint != null) {
                // Service is authoritative (it may have advanced while we were backgrounded)
                currentPoint = svcPoint
                lastCenter = svcPoint
                map.controller.animateTo(svcPoint)
                updateStatus()
            } else {
                val p = currentPoint
                if (p != null && userHasInteracted) svc.update(p, speedMps, bearing, moving)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            mockService = null
        }
    }

    private fun ensureServiceBound() {
        // A location-type foreground service requires location permission to start.
        if (!hasLocationPermission()) {
            Toast.makeText(this, "위치 권한이 필요합니다.", Toast.LENGTH_SHORT).show()
            return
        }
        val i = Intent(this, MockLocationService::class.java)
        try {
            ContextCompat.startForegroundService(this, i)
        } catch (e: Exception) {
            return
        }
        if (!bound) bound = bindService(i, connection, Context.BIND_AUTO_CREATE)
        serviceStarted = true
    }

    /** Callback from the service after each injected fix (auto-move follows on the map). */
    private fun onServicePush(p: GeoPoint, brng: Float, mv: Boolean) {
        if (!injecting) return
        currentPoint = p
        bearing = brng
        // Don't fight the finger: while the user pans, leave the map where they put it.
        if (mv && !userTouching) smoothPanTo(p, MockLocationService.TICK_INTERVAL_MS)

        // The service clears `moving` once it runs off the end of the route.
        if (routeActive && !mv) {
            arriveAtRouteEnd(routeEnd ?: p)
            return
        }
        updateStatus()
    }

    /**
     * Pans the map to [target] at a constant rate over [durationMs]. osmdroid's own
     * `animateTo` eases in/out, which makes the map visibly stop and restart on every
     * push; a linear interpolation over exactly one tick keeps the motion continuous.
     */
    private fun smoothPanTo(target: GeoPoint, durationMs: Long) {
        mapPanAnimator?.cancel()
        val center = map.mapCenter
        val fromLat = center.latitude
        val fromLon = center.longitude
        val dLat = target.latitude - fromLat
        val dLon = target.longitude - fromLon
        if (dLat == 0.0 && dLon == 0.0) return

        mapPanAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                val f = (anim.animatedValue as Float).toDouble()
                map.controller.setCenter(GeoPoint(fromLat + dLat * f, fromLon + dLon * f))
            }
            start()
        }
    }

    private fun cancelMapPan() {
        mapPanAnimator?.cancel()
        mapPanAnimator = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        Configuration.getInstance().load(this, getSharedPreferences("osmdroid", Context.MODE_PRIVATE))
        // OSM tile servers block generic/"com.example" User-Agents. Use a unique,
        // identifying value so tile requests are not rejected ("Access blocked").
        Configuration.getInstance().userAgentValue = "FakeGPS-ywkim/1.0"
        // A rejection notice ("Access blocked", "API Key Required") comes back as a real
        // 200-PNG, so osmdroid caches it like a normal tile. Purge the cache once per
        // tile-source change so those stale images don't keep showing.
        clearStaleTileCacheOnce()

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        locationManager = getSystemService(LOCATION_SERVICE) as LocationManager
        fusedClient = LocationServices.getFusedLocationProviderClient(this)

        setupMap()
        setupControls()
        updateStatus()
        requestPermissionsIfNeeded()
    }

    /** Deletes the osmdroid tile cache once, to drop stale rejection-notice images. */
    private fun clearStaleTileCacheOnce() {
        val prefs = getSharedPreferences("fakegps", Context.MODE_PRIVATE)
        // Bump this key whenever the tile source changes, to evict the previous server's tiles.
        if (prefs.getBoolean("tilecache_cleared_v3_osm", false)) return
        try {
            val cache = Configuration.getInstance().osmdroidTileCache
            cache?.listFiles()?.forEach { deleteRecursively(it) }
        } catch (_: Exception) {}
        prefs.edit().putBoolean("tilecache_cleared_v3_osm", true).apply()
    }

    private fun deleteRecursively(f: File) {
        if (f.isDirectory) f.listFiles()?.forEach { deleteRecursively(it) }
        f.delete()
    }

    private fun setupMap() {
        map = binding.map
        // CARTO's basemaps now require an API key and serve an "API Key Required" image
        // instead of tiles, so use OSM's own tiles. They need no key — only a real,
        // identifying User-Agent, which is set in onCreate().
        val osm = XYTileSource(
            "OSM-Mapnik", 0, 19, 256, ".png",
            arrayOf(
                "https://tile.openstreetmap.org/",
                "https://a.tile.openstreetmap.org/",
                "https://b.tile.openstreetmap.org/",
                "https://c.tile.openstreetmap.org/"
            ),
            "© OpenStreetMap contributors"
        )
        map.setTileSource(osm)
        map.setMultiTouchControls(true)
        map.isTilesScaledToDpi = true
        map.setMinZoomLevel(3.0)
        map.setMaxZoomLevel(21.0)
        map.setFlingEnabled(false)
        map.zoomController.setVisibility(CustomZoomButtonsController.Visibility.ALWAYS)

        map.controller.setZoom(18.0)
        map.controller.setCenter(GeoPoint(37.5665, 126.9780))

        map.overlays.add(MapEventsOverlay(object : MapEventsReceiver {
            override fun singleTapConfirmedHelper(p: GeoPoint): Boolean = handleMapTap(p)
            override fun longPressHelper(p: GeoPoint): Boolean = false
        }))
        map.overlays.add(TouchTracker())

        map.addMapListener(object : MapListener {
            override fun onScroll(event: ScrollEvent?): Boolean {
                // Drag only steers the location when Auto isn't driving it.
                if (userTouching && dragActive && !routeActive) {
                    val c = map.mapCenter
                    onUserMovedMapTo(GeoPoint(c.latitude, c.longitude))
                }
                return false
            }
            override fun onZoom(event: ZoomEvent?): Boolean {
                updateStatus()
                return false
            }
        })
    }

    private fun setupControls() {
        binding.dragToggleButton.setOnClickListener {
            if (dragActive) stopDrag() else startDrag()
            updateToggleButtonsUI()
        }

        binding.autoToggleButton.setOnClickListener {
            if (routeActive) stopRoute() else startRoute()
            updateToggleButtonsUI()
        }

        binding.setRoutePointsButton.setOnClickListener {
            beginRoutePicking()
        }

        binding.undoWaypointButton.setOnClickListener {
            undoLastWaypoint()
        }

        binding.speedMinusButton.setOnClickListener { changeSpeed(-1) }

        binding.speedPlusButton.setOnClickListener { changeSpeed(+1) }

        binding.myLocationButton.setOnClickListener {
            goToCurrentRealLocation(force = true)
        }

        updateToggleButtonsUI()
        updateSpeedText()
    }

    private fun updateToggleButtonsUI() {
        binding.dragToggleButton.text = if (dragActive) "Drag ON" else "Drag OFF"
        binding.dragToggleButton.backgroundTintList =
            ColorStateList.valueOf(if (dragActive) COLOR_ON else COLOR_OFF)

        binding.autoToggleButton.text = if (routeActive) "Auto ON" else "Auto OFF"
        binding.autoToggleButton.backgroundTintList =
            ColorStateList.valueOf(if (routeActive) COLOR_ROUTE_ON else COLOR_OFF)
    }

    /** Adjusts the travel speed, applying it live if auto-move is already running. */
    private fun changeSpeed(deltaKmh: Int) {
        routeSpeedKmh = (routeSpeedKmh + deltaKmh).coerceIn(1, 200)
        updateSpeedText()
        if (routeActive) {
            speedMps = routeSpeedKmh / 3.6f
            mockService?.setSpeed(speedMps)
            updateStatus()
        }
    }

    private fun updateSpeedText() {
        binding.speedValueText.text = "$routeSpeedKmh km/h"
    }

    // ---- Route picking (tap the map to append waypoints, in order) ----------

    private fun handleMapTap(p: GeoPoint): Boolean {
        if (!picking) return false
        addWaypoint(p)
        return true
    }

    /** "경로 지정": clears the old route and starts collecting taps as waypoints. */
    private fun beginRoutePicking() {
        if (routeActive) {
            stopRoute()
            updateToggleButtonsUI()
        }
        clearRouteMarkers()
        clearRoutePolyline()
        waypoints.clear()
        routeEnd = null
        routeFetchPending = false
        routeFetchSeq++ // discard any in-flight fetch
        picking = true
        Toast.makeText(
            this,
            "경로 지정 — 출발점부터 차례로 탭하세요. 다 찍었으면 Auto ON",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun addWaypoint(p: GeoPoint) {
        waypoints.add(p)
        val marker = createRouteMarker(p, COLOR_ON)
        waypointMarkers.add(marker)
        map.overlays.add(marker)
        recolorWaypointMarkers()
        map.invalidate()

        if (waypoints.size < 2) {
            Toast.makeText(this, "출발점 지정됨 — 경유지를 이어서 탭하세요", Toast.LENGTH_SHORT).show()
            return
        }
        refreshRoutePreview()
    }

    /** "경로 취소": drops the most recently tapped waypoint and re-routes what's left. */
    private fun undoLastWaypoint() {
        if (routeActive) {
            Toast.makeText(this, "자동 이동 중에는 경로를 바꿀 수 없습니다 (Auto OFF 후 사용)", Toast.LENGTH_SHORT).show()
            return
        }
        if (waypoints.isEmpty()) {
            Toast.makeText(this, "취소할 지점이 없습니다", Toast.LENGTH_SHORT).show()
            return
        }

        waypoints.removeAt(waypoints.lastIndex)
        map.overlays.remove(waypointMarkers.removeAt(waypointMarkers.lastIndex))
        recolorWaypointMarkers()
        map.invalidate()

        // Undoing is an edit, so keep collecting taps: the next tap replaces what was removed.
        picking = true

        if (waypoints.size >= 2) {
            refreshRoutePreview()
        } else {
            // Nothing left to route between; drop the preview and any in-flight fetch.
            routeFetchSeq++
            routeFetchPending = false
            clearRoutePolyline()
        }
        Toast.makeText(this, "마지막 지점 취소 — 남은 지점 ${waypoints.size}개", Toast.LENGTH_SHORT).show()
    }

    /** Start is green, the current last point is red, everything between is blue. */
    private fun recolorWaypointMarkers() {
        waypointMarkers.forEachIndexed { i, marker ->
            val tint = when {
                i == 0 -> COLOR_ON
                i == waypointMarkers.lastIndex -> COLOR_MARKER_END
                else -> COLOR_ROUTE_ON
            }
            val icon = ContextCompat.getDrawable(this, R.drawable.ic_marker)?.mutate()
            icon?.setTint(tint)
            marker.icon = icon
        }
    }

    /** Re-routes through every waypoint picked so far, so the preview line stays current. */
    private fun refreshRoutePreview() {
        if (waypoints.size < 2) return
        val chain = waypoints.toList()
        val seq = ++routeFetchSeq
        clearRoutePolyline()
        routeFetchPending = true
        fetchRoadRoute(chain) { route, error ->
            if (seq != routeFetchSeq) return@fetchRoadRoute // a newer tap superseded this one
            routeFetchPending = false
            if (route != null) {
                routePolyline = route
                showRoutePolyline(route)
            } else {
                // Quiet on success — the drawn line is the feedback; only failures need words.
                Toast.makeText(this, "도로 경로 실패: $error — 직선으로 이동합니다", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun createRouteMarker(p: GeoPoint, tint: Int): Marker {
        val marker = Marker(map)
        marker.setPosition(p)
        marker.setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
        // A marker consumes taps by default; let them fall through so a waypoint can be
        // placed on top of an existing one.
        marker.setOnMarkerClickListener { _, _ -> false }
        val icon = ContextCompat.getDrawable(this, R.drawable.ic_marker)?.mutate()
        icon?.setTint(tint)
        marker.icon = icon
        return marker
    }

    private fun clearRouteMarkers() {
        waypointMarkers.forEach { map.overlays.remove(it) }
        waypointMarkers.clear()
        map.invalidate()
    }

    // ---- Road routing (OSRM demo server — no API key, low-volume use only) ------

    /** Routes through [points] in order (start, waypoints..., end) — OSRM takes them all. */
    private fun fetchRoadRoute(
        points: List<GeoPoint>,
        onResult: (List<GeoPoint>?, String?) -> Unit
    ) {
        // OSRM wants lon,lat and a '.' decimal separator regardless of device locale.
        val coords = points.joinToString(";") {
            String.format(java.util.Locale.US, "%.6f,%.6f", it.longitude, it.latitude)
        }
        Thread {
            var route: List<GeoPoint>? = null
            var error: String? = null
            for (host in ROUTING_HOSTS) {
                val url = "$host/route/v1/driving/$coords?overview=full&geometries=geojson"
                try {
                    val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 10000
                        readTimeout = 10000
                        setRequestProperty("User-Agent", "FakeGPS-ywkim/1.0")
                        setRequestProperty("Accept", "application/json")
                    }
                    try {
                        val code = conn.responseCode
                        if (code != HttpURLConnection.HTTP_OK) {
                            error = "HTTP $code"
                            continue
                        }
                        val body = conn.inputStream.bufferedReader().use { it.readText() }
                        val parsed = parseOsrmRoute(body)
                        if (parsed != null) {
                            route = parsed
                            error = null
                            break
                        }
                        error = "경로 없음(${JSONObject(body).optString("code", "?")})"
                    } finally {
                        conn.disconnect()
                    }
                } catch (e: Exception) {
                    error = e.javaClass.simpleName + (e.message?.let { ": $it" } ?: "")
                }
            }
            runOnUiThread { onResult(route, error) }
        }.start()
    }

    private fun parseOsrmRoute(json: String): List<GeoPoint>? {
        return try {
            val root = JSONObject(json)
            if (root.optString("code") != "Ok") return null
            val routes = root.optJSONArray("routes") ?: return null
            if (routes.length() == 0) return null
            val coords = routes.getJSONObject(0).getJSONObject("geometry").getJSONArray("coordinates")
            val points = ArrayList<GeoPoint>(coords.length())
            for (i in 0 until coords.length()) {
                val c = coords.getJSONArray(i)
                points.add(GeoPoint(c.getDouble(1), c.getDouble(0))) // GeoJSON is [lon, lat]
            }
            points.takeIf { it.size >= 2 }
        } catch (_: Exception) {
            null
        }
    }

    private fun showRoutePolyline(points: List<GeoPoint>) {
        routeLineOverlay?.let { map.overlays.remove(it) }
        val line = Polyline(map)
        line.setPoints(points)
        line.setColor(COLOR_ROUTE_ON)
        line.setWidth(6f)
        routeLineOverlay = line
        map.overlays.add(line)
        map.invalidate()
    }

    private fun clearRoutePolyline() {
        routeLineOverlay?.let { map.overlays.remove(it) }
        routeLineOverlay = null
        routePolyline = null
    }

    // ---- Route auto-move (start -> end at the set speed) --------------------

    private fun startRoute(): Boolean {
        if (waypoints.size < 2) {
            Toast.makeText(this, "'경로 지정'을 누르고 지도에서 2개 이상 탭하세요", Toast.LENGTH_SHORT).show()
            return false
        }
        if (routeFetchPending) {
            Toast.makeText(this, "도로 경로를 계산 중입니다. 잠시 후 다시 시도하세요", Toast.LENGTH_SHORT).show()
            return false
        }
        if (!ensureInjecting()) return false

        picking = false // the waypoint list is now fixed for this run

        // Follow the fetched road route if we have one; otherwise run the tapped waypoints as
        // straight legs. Copy it so this run is a distinct instance: the service resumes a route
        // it recognises and starts fresh on one it doesn't, which is what each case needs here.
        val path = (routePolyline?.takeIf { it.size >= 2 } ?: waypoints).toList()
        val start = path.first()
        routeEnd = path.last() // keep arrival detection aligned with where the path actually ends
        activeRoutePath = path

        currentPoint = start
        lastCenter = start
        bearing = start.bearingTo(path[1]).toFloat()
        speedMps = routeSpeedKmh / 3.6f
        moving = true
        routeActive = true

        map.controller.animateTo(start)
        mockService?.updateRoute(path, speedMps)
        updateStatus()
        Toast.makeText(
            this,
            "자동 이동 시작 — 경유지 ${waypoints.size}곳을 따라 이동합니다",
            Toast.LENGTH_SHORT
        ).show()
        return true
    }

    private fun stopRoute() {
        if (!routeActive) return
        routeActive = false
        moving = false
        speedMps = 0f
        activeRoutePath = null
        cancelMapPan()
        mockService?.stopMoving()

        if (dragActive) {
            // Drag mode stays on: hold the position we stopped at.
            currentPoint?.let { mockService?.update(it, 0f, bearing, false) }
            updateStatus()
        } else {
            stopInjecting()
        }
    }

    private fun arriveAtRouteEnd(target: GeoPoint) {
        currentPoint = target
        stopRoute()
        map.controller.animateTo(target)
        updateToggleButtonsUI()
        Toast.makeText(this, "도착점에 도달했습니다", Toast.LENGTH_SHORT).show()
    }

    /** Tracks finger state without consuming touches, so the map still pans/zooms. */
    private inner class TouchTracker : Overlay() {
        override fun onTouchEvent(event: MotionEvent, mapView: MapView): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    userTouching = true
                    userHasInteracted = true
                    movedWhileTouching = false
                    cancelMapPan() // hand the map back to the finger immediately
                    // While Auto is running the route owns the location: the finger only pans
                    // the map to look around, and the auto-move keeps going untouched.
                    if (routeActive) return false
                    moving = false
                    mockService?.stopMoving()
                    val c = mapView.mapCenter
                    lastCenter = GeoPoint(c.latitude, c.longitude)
                    lastMoveTimeMs = SystemClock.elapsedRealtime()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    userTouching = false
                    if (!routeActive) {
                        // Location stays fixed where the finger lifted.
                        moving = false
                        speedMps = 0f
                        currentPoint?.let { if (dragActive) mockService?.update(it, 0f, bearing, false) }
                    }
                    updateStatus()
                }
            }
            return false
        }
    }

    /** On each user-driven scroll, the map center (crosshair) becomes the fake fix. */
    private fun onUserMovedMapTo(center: GeoPoint) {
        if (!dragActive) return
        val now = SystemClock.elapsedRealtime()
        val dt = ((now - lastMoveTimeMs).coerceAtLeast(1L)) / 1000.0
        val prev = lastCenter
        if (prev != null) {
            val meters = prev.distanceToAsDouble(center)
            if (meters > 0.01) {
                bearing = prev.bearingTo(center).toFloat()
                movedWhileTouching = true
                speedMps = (meters / dt).toFloat().coerceAtMost(83f)
            }
        }
        currentPoint = center
        moving = false
        mockService?.update(center, speedMps, bearing, false)
        lastCenter = center
        lastMoveTimeMs = now
        updateStatus()
    }

    // ---- Start / stop --------------------------------------------------------

    /** Starts the foreground service if it isn't running. False if it couldn't (no permission). */
    private fun ensureInjecting(): Boolean {
        if (!hasLocationPermission()) {
            requestPermissionsIfNeeded()
            return false
        }
        userHasInteracted = true
        ensureServiceBound()
        return true
    }

    /** Left button: drag the map to move the fake location. */
    private fun startDrag(): Boolean {
        if (!ensureInjecting()) return false
        dragActive = true

        // Auto-move owns the position while it runs; otherwise start at the crosshair.
        if (!routeActive) {
            moving = false
            speedMps = 0f
            val c = map.mapCenter
            val center = GeoPoint(c.latitude, c.longitude)
            currentPoint = center
            lastCenter = center
            mockService?.update(center, 0f, bearing, false)
        }

        updateStatus()
        Toast.makeText(this, "드래그 모드 — 지도를 드래그해 위치를 이동하세요", Toast.LENGTH_SHORT).show()
        return true
    }

    private fun stopDrag() {
        dragActive = false
        if (routeActive) {
            // Auto-move continues; only the drag-to-move behaviour is switched off.
            updateStatus()
            Toast.makeText(this, "드래그 모드 해제 — 자동 이동은 계속됩니다", Toast.LENGTH_SHORT).show()
            return
        }
        stopInjecting()
        Toast.makeText(this, "Fake GPS 멈춤 — 실제 위치로 복귀합니다", Toast.LENGTH_SHORT).show()
    }

    /** Tears the mock down entirely and hands the device back to the real GPS. */
    private fun stopInjecting() {
        moving = false
        speedMps = 0f
        activeRoutePath = null
        cancelMapPan()

        // Clear the mock so the device's real GPS takes over again. Delivering
        // ACTION_STOP works whether or not binding has completed yet.
        if (bound) {
            try { unbindService(connection) } catch (_: Exception) {}
            bound = false
        }
        mockService = null
        try {
            startService(Intent(this, MockLocationService::class.java).setAction(MockLocationService.ACTION_STOP))
        } catch (_: Exception) {}
        serviceStarted = false

        // Return the map (and reported position) to the real current location
        goToCurrentRealLocation(force = true)
        updateToggleButtonsUI()
        updateStatus()
    }

    // ---- Startup / current location ---------------------------------------

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun isLocationServiceEnabled(): Boolean = try {
        locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
            locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
    } catch (_: Exception) { false }

    @SuppressLint("MissingPermission")
    private fun goToCurrentRealLocation(force: Boolean = true) {
        if (!hasLocationPermission()) return
        if (!isLocationServiceEnabled()) {
            Toast.makeText(this, "위치 서비스가 꺼져 있습니다. 설정에서 켜주세요.", Toast.LENGTH_LONG).show()
            try { startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) } catch (_: Exception) {}
            return
        }
        try {
            fusedClient.lastLocation.addOnSuccessListener { loc -> if (loc != null) centerOnReal(loc, force) }
        } catch (_: SecurityException) {}
        try {
            val cts = CancellationTokenSource()
            fusedClient.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, cts.token)
                .addOnSuccessListener { loc ->
                    if (loc != null) centerOnReal(loc, force) else fallbackToLocationManager(force)
                }
                .addOnFailureListener { fallbackToLocationManager(force) }
        } catch (e: SecurityException) {
        } catch (e: Throwable) {
            fallbackToLocationManager(force)
        }
    }

    @SuppressLint("MissingPermission")
    private fun fallbackToLocationManager(force: Boolean) {
        if (!hasLocationPermission()) return
        var best: Location? = null
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)) {
            try {
                val l = locationManager.getLastKnownLocation(p)
                if (l != null && (best == null || l.time > best.time)) best = l
            } catch (_: Exception) {}
        }
        best?.let { centerOnReal(it, force) }

        startupListener?.let { try { locationManager.removeUpdates(it) } catch (_: Exception) {} }
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                centerOnReal(location, force)
                try { locationManager.removeUpdates(this) } catch (_: Exception) {}
                startupListener = null
            }
            @Suppress("OVERRIDE_DEPRECATION")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
        }
        startupListener = listener
        var requested = false
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            try {
                if (locationManager.isProviderEnabled(p)) {
                    locationManager.requestLocationUpdates(p, 0L, 0f, listener, Looper.getMainLooper())
                    requested = true
                }
            } catch (_: Exception) {}
        }
        if (!requested && best == null) {
            Toast.makeText(this, "현재 위치를 가져올 수 없습니다.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun centerOnReal(loc: Location, force: Boolean) {
        if (!force && userHasInteracted) return
        val gp = GeoPoint(loc.latitude, loc.longitude)
        map.post {
            map.controller.setZoom(18.0)
            map.controller.setCenter(gp)
        }
        currentPoint = gp
        lastCenter = gp
        // "현재 위치" button while active: snap the fake fix to the real spot too
        if (force && injecting) {
            moving = false
            speedMps = 0f
            mockService?.update(gp, 0f, bearing, false)
        }
        updateStatus()
    }

    private fun maybeShowMockDialog() {
        if (mockPrompted) return
        mockPrompted = true
        showMockAppDialog()
    }

    private fun updateStatus() {
        val p = currentPoint
        if (!injecting) {
            binding.statusText.text = "■ 멈춤 · 실제 GPS 사용 중 (Drag 또는 Auto ON으로 시작)"
            if (p != null) {
                binding.coordText.text = String.format("%.6f, %.6f  (zoom %.1f)", p.latitude, p.longitude, map.zoomLevelDouble)
            }
            return
        }
        val state = when {
            routeActive -> {
                val kmh = (speedMps * 3.6f).toInt()
                val panning = if (userTouching) " · 지도 둘러보는 중" else ""
                "자동 이동 중(경로) · 방위 ${bearing.toInt()}° · $kmh km/h$panning"
            }
            userTouching -> "드래그 중 (위치 실시간 이동)"
            else -> "위치 고정됨 (백그라운드 유지)"
        }
        binding.statusText.text = "● Fake GPS 실행 중: $state"
        if (p != null) {
            binding.coordText.text = String.format("%.6f, %.6f  (zoom %.1f)", p.latitude, p.longitude, map.zoomLevelDouble)
        }
    }

    private fun showMockAppDialog() {
        AlertDialog.Builder(this)
            .setTitle("모의 위치 앱 설정 필요")
            .setMessage(
                "이 앱을 모의 위치 앱으로 지정해야 가짜 GPS를 주입할 수 있습니다.\n\n" +
                    "1. 설정 > 휴대전화 정보 > 빌드 번호 7회 탭 (개발자 옵션 활성화)\n" +
                    "2. 설정 > 개발자 옵션 > '모의 위치 앱 선택'\n" +
                    "3. 'Fake GPS' 선택 후 다시 시도"
            )
            .setPositiveButton("개발자 옵션 열기") { _, _ ->
                try {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
                } catch (e: Exception) {
                    startActivity(Intent(Settings.ACTION_SETTINGS))
                }
            }
            .setNegativeButton("닫기", null)
            .show()
    }

    // ---- Permissions & lifecycle ------------------------------------------

    private fun requestPermissionsIfNeeded() {
        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val needed = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), 1001)
        } else {
            goToCurrentRealLocation(force = false)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001 && grantResults.any { it == PackageManager.PERMISSION_GRANTED }) {
            goToCurrentRealLocation(force = false)
        }
    }

    override fun onStart() {
        super.onStart()
        if (serviceStarted) ensureServiceBound()
    }

    override fun onResume() {
        super.onResume()
        map.onResume()
    }

    override fun onPause() {
        super.onPause()
        map.onPause()
    }

    override fun onStop() {
        super.onStop()
        // Unbind but keep the service running so injection continues in the background.
        if (bound) {
            mockService?.onPush = null
            mockService?.onError = null
            try { unbindService(connection) } catch (_: Exception) {}
            bound = false
            mockService = null
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        cancelMapPan()
        startupListener?.let { try { locationManager.removeUpdates(it) } catch (_: Exception) {} }
    }

    companion object {
        // OSRM-compatible public routing servers, tried in order (no API key required).
        private val ROUTING_HOSTS = listOf(
            "https://routing.openstreetmap.de/routed-car",
            "https://router.project-osrm.org"
        )

        private val COLOR_ON = Color.parseColor("#43A047")
        private val COLOR_OFF = Color.parseColor("#757575")
        private val COLOR_ROUTE_ON = Color.parseColor("#1E88E5")
        private val COLOR_MARKER_END = Color.parseColor("#E53935")
    }
}
