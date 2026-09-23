package com.example.androidcctv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import org.json.JSONObject

/**
 * 카메라·HTTP 서버를 안고 도는 포그라운드 서비스.
 * 화면이 꺼져도 살아 있도록 WakeLock 과 WifiLock 을 잡는다.
 */
class CctvService : LifecycleService(), HttpServer.Bridge {

    companion object {
        private const val TAG = "CctvService"
        private const val CHANNEL_ID = "cctv_running"
        private const val NOTIF_ID = 1001

        const val ACTION_START = "com.example.androidcctv.START"
        const val ACTION_STOP = "com.example.androidcctv.STOP"

        @Volatile
        var isRunning = false
            private set

        @Volatile
        var publicUrl: String = ""
            private set

        /** 서비스는 떠 있지만 카메라가 꺼진 대기 상태면 false */
        @Volatile
        var cameraOn = false
            private set

        /** 카메라가 꺼져 있으면 쓸 수 없는 동작 */
        private val CAMERA_ACTIONS = setOf("torch", "zoom", "snapshot", "record", "restart", "prepare")

        /** 배터리 정보 캐시 시간. 상태 조회마다 sticky 브로드캐스트를 읽으면 그것도 비용이다. */
        private const val BATTERY_TTL_MS = 10_000L

        fun start(ctx: Context) {
            val i = Intent(ctx, CctvService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(ctx, i)
        }

        fun stop(ctx: Context) {
            val i = Intent(ctx, CctvService::class.java).setAction(ACTION_STOP)
            try {
                ctx.startService(i)
            } catch (t: Throwable) {
                ctx.stopService(Intent(ctx, CctvService::class.java))
            }
        }
    }

    private lateinit var prefs: Prefs
    private lateinit var store: Storage
    private lateinit var server: HttpServer
    private lateinit var camera: CameraController
    private lateinit var talk: TalkPlayer

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val ui = Handler(Looper.getMainLooper())
    private var startedAt = 0L
    private var lastMotionFile: String? = null

    private var lastNotificationText = ""

    // 알림 갱신도 공짜가 아니다(주소 조회 + 시스템 UI 작업). 주기를 늘리고
    // 내용이 실제로 달라졌을 때만 다시 그린다.
    /** 마지막으로 시청자가 있었던 시각(촬영 속도 절전 판단용) */
    private var busySince = 0L

    /** 마지막으로 H.264 시청자가 있었던 시각(인코더 절전 판단용) */
    private var h264Since = 0L

    private val ticker = object : Runnable {
        override fun run() {
            if (!isRunning) return
            checkIdle()
            updateNotification()
            // 아무도 안 보고 절전까지 들어갔으면 알림 내용이 바뀔 일이 거의 없다.
            // 절전에 들어가기 전까지는 20초마다 확인해야 제때 내려갈 수 있다.
            val winding = camera.fullRate || camera.encoderWanted
            val busy = server.viewers > 0 || camera.isRecording
            ui.postDelayed(this, if (busy || winding) 20_000 else 60_000)
        }
    }

    /**
     * 시청자도 녹화도 없는 상태가 이어지면 H.264 경로를 놓는다.
     * 카메라는 감지에 필요한 낮은 속도로만 돌고, 인코더 블록은 아예 멈춘다.
     */
    private fun checkIdle() {
        if (!prefs.idleSleep || !camera.enabled) return
        val now = System.currentTimeMillis()
        val idleMs = prefs.idleAfterSec * 1000L
        val recording = camera.isRecording

        // 인코더: H.264 시청자와 녹화만 필요로 한다.
        if (VideoHub.viewers.get() > 0 || recording) {
            h264Since = now
        } else {
            if (h264Since == 0L) h264Since = now
            if (camera.encoderWanted && now - h264Since > idleMs) {
                Log.d(TAG, "H.264 시청자가 없어 인코더를 놓습니다")
                camera.sleepEncoder()
            }
        }

        // 촬영 속도: MJPEG 시청자도 제 속도가 필요하므로 전체 시청자 수로 본다.
        if (server.viewers > 0 || recording) {
            busySince = now
        } else {
            if (busySince == 0L) busySince = now
            if (camera.fullRate && now - busySince > idleMs) {
                Log.d(TAG, "시청자가 없어 촬영 속도를 낮춥니다")
                camera.dropFullRate()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        store = Storage(this)
        server = HttpServer(this, this)
        camera = CameraController(this, this, prefs, store)
        talk = TalkPlayer(this)
        camera.onMotion = { at, file ->
            lastMotionFile = file?.name
            Log.d(TAG, "motion at $at file=${file?.name}")
        }
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)

        if (intent?.action == ACTION_STOP) {
            shutdown()
            return START_NOT_STICKY
        }

        if (!hasCameraPermission()) {
            Log.e(TAG, "카메라 권한이 없어 서비스를 시작할 수 없습니다")
            stopSelf()
            return START_NOT_STICKY
        }

        if (!isRunning) {
            startedAt = System.currentTimeMillis()
            try {
                ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(), foregroundType())
            } catch (t: Throwable) {
                Log.e(TAG, "startForeground 실패", t)
                stopSelf()
                return START_NOT_STICKY
            }
            acquireLocks()
            if (!server.start(prefs.port)) {
                Log.e(TAG, server.lastError ?: "서버 시작 실패")
            }
            // 원격으로 꺼 둔 상태였다면(재부팅·시스템 재시작 포함) 대기 상태로 올라온다.
            if (prefs.cameraEnabled) camera.start()
            cameraOn = camera.enabled
            isRunning = true
            prefs.wasRunning = true
            ui.post(ticker)
        } else if (intent?.action == ACTION_START) {
            // 대기 중에 앱에서 [CCTV 켜기]를 누른 경우
            switchCamera(true)
        }
        publicUrl = urlNow()
        return START_STICKY
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }

    override fun onDestroy() {
        shutdownInternal()
        super.onDestroy()
    }

    private fun shutdown() {
        prefs.wasRunning = false
        shutdownInternal()
        stopSelf()
    }

    private fun shutdownInternal() {
        if (!isRunning) return
        isRunning = false
        cameraOn = false
        ui.removeCallbacks(ticker)
        talk.stop()
        camera.release()
        server.stop()
        releaseLocks()
        StreamHub.reset()
        publicUrl = ""
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    /**
     * 카메라만 켜고 끈다. 서비스·HTTP 서버·WakeLock·WifiLock 은 그대로 둔다.
     * 잠금까지 풀면 Doze 에서 서버가 응답하지 못해 원격으로 다시 켤 수 없게 된다.
     * 카메라 파이프라인(센서·ISP·인코더)이 멈추므로 전력은 크게 준다.
     *
     * @return 실패 사유(성공 시 null)
     */
    @Synchronized
    private fun switchCamera(on: Boolean): String? {
        if (!isRunning) return "서비스가 실행 중이 아닙니다"
        if (on == camera.enabled) return null
        if (on) {
            if (!hasCameraPermission()) return "카메라 권한이 없습니다"
            camera.clearError()
            camera.start()
        } else {
            camera.stop()
            server.closeStreams()      // 시청자들이 30초 동안 빈 스트림을 붙잡고 있지 않게
        }
        prefs.cameraEnabled = on
        cameraOn = on
        ui.post { updateNotification() }
        return null
    }

    // ------------------------------------------------------------- 권한 · 잠금

    private fun hasCameraPermission() =
        ContextCompat.checkSelfPermission(this, android.Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    /** Android 14+ 는 권한이 있는 타입만 선언해야 예외가 나지 않는다. */
    private fun foregroundType(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return 0
        return ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "cctv:service").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "wakelock", t)
        }
        acquireWifiLock()
    }

    @Suppress("DEPRECATION")
    private fun acquireWifiLock() {
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            // HIGH_PERF 는 Wi‑Fi 절전을 통째로 끄기 때문에 전력 소모가 크다. 기본은 일반 잠금.
            val mode = if (prefs.highPerfWifi) {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            } else {
                WifiManager.WIFI_MODE_FULL
            }
            wifiLock = wm.createWifiLock(mode, "cctv:wifi").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "wifilock", t)
        }
    }

    /** Wi‑Fi 잠금 모드를 바꾼 뒤 다시 잡는다. */
    private fun refreshWifiLock() {
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (ignored: Throwable) {
        }
        wifiLock = null
        if (isRunning) acquireWifiLock()
    }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (ignored: Throwable) {
        }
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (ignored: Throwable) {
        }
        wakeLock = null
        wifiLock = null
    }

    // ------------------------------------------------------------- 알림

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val ch = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        ch.setShowBadge(false)
        ch.enableVibration(false)
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            pendingFlags()
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, CctvService::class.java).setAction(ACTION_STOP),
            pendingFlags()
        )
        val detail = notificationText()
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_cctv)
            .setContentTitle(if (isRunning && !camera.enabled) "CCTV 대기 중 (카메라 꺼짐)" else "CCTV 실행 중")
            .setContentText(detail)
            .setStyle(NotificationCompat.BigTextStyle().bigText(detail))
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(open)
            .addAction(0, "중지", stop)
            .build()
    }

    private fun pendingFlags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }

    private fun notificationText(): String {
        if (!isRunning) return "준비 중…"
        if (!camera.enabled) return "${urlNow()}  ·  원격으로 다시 켤 수 있음"
        val viewers = server.viewers
        val rate = if (viewers > 0 && VideoHub.kbps > 0) "${VideoHub.kbps} kbps" else "대기 중"
        return "${urlNow()}  ·  시청자 ${viewers}명  ·  $rate"
    }

    private fun updateNotification() {
        val text = notificationText()
        if (text == lastNotificationText) return
        lastNotificationText = text
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification())
        } catch (ignored: Throwable) {
        }
    }

    private fun urlNow(): String = "http://${NetUtil.primaryIp()}:${server.port}"

    // ------------------------------------------------------------- HttpServer.Bridge

    override fun token(): String = prefs.token

    override fun storage(): Storage = store

    override fun requestFrame() = camera.requestSnapshot()

    /**
     * 시청자가 붙었다. 절전 중이었으면 깨운다.
     * @param encoder H.264 가 필요하면 true, MJPEG·스냅샷이면 false(촬영 속도만 올린다)
     */
    override fun requestVideo(encoder: Boolean) {
        val now = System.currentTimeMillis()
        busySince = now
        if (encoder) {
            h264Since = now
            camera.requestEncoder()
        } else {
            camera.requestFullRate()
        }
    }

    override fun cameraOn(): Boolean = camera.enabled

    /**
     * 원격 마이크 → 폰 스피커. 카메라와 무관하므로 대기 상태(카메라 꺼짐)에서도 쓸 수 있다.
     * AudioTrack.write 가 막히는 동안 이 HTTP 스레드가 기다리며 보내는 속도가 맞춰진다.
     */
    override fun talk(audio: ByteArray, sampleRate: Int, end: Boolean): JSONObject {
        val res = JSONObject()
        if (!prefs.talkEnabled) {
            talk.stop()
            return res.put("ok", false).put("error", "폰에서 말하기가 꺼져 있습니다")
        }
        if (end) {
            talk.stop()
            return res.put("ok", true).put("talking", false)
        }
        // 첫 조각에서 저장된 음량을 실제로 적용한다(서비스 시작만으로 폰 볼륨을 건드리지 않도록).
        if (!talk.active) talk.setVolume(prefs.talkVolume)
        val err = talk.play(audio, sampleRate)
        return res.put("ok", err == null).put("talking", talk.active)
            .also { if (err != null) it.put("error", err) }
    }

    override fun status(): JSONObject {
        val battery = batteryInfo()
        val motion = JSONObject()
            .put("enabled", prefs.motionEnabled)
            .put("sensitivity", prefs.motionSensitivity)
            .put("cooldown", prefs.motionCooldown)
            .put("saveShot", prefs.motionSaveShot)
            .put("score", String.format("%.4f", camera.motionScore).toDouble())
            .put("count", camera.motionCount)
            .put("lastAt", camera.lastMotionAt)
            .put("lastFile", lastMotionFile ?: JSONObject.NULL)

        val recording = JSONObject()
            .put("available", camera.h264Active)
            .put("active", camera.isRecording)
            .put("file", camera.recordingFile?.name ?: JSONObject.NULL)
            .put(
                "elapsed",
                if (camera.isRecording) (System.currentTimeMillis() - camera.recordingStartedAt) / 1000 else 0
            )
            .put("sizeMb", camera.recordedBytes / (1024 * 1024))
            .put("audio", false)

        val stream = JSONObject()
            .put("h264", JSONObject()
                .put("enabled", prefs.h264Enabled)
                .put("ready", VideoHub.ready)
                .put("codec", VideoHub.codecString ?: JSONObject.NULL)
                .put("width", VideoHub.width)
                .put("height", VideoHub.height)
                .put("kbps", VideoHub.kbps)
                .put("bitrateKbps", prefs.bitrateKbps)
                .put("keyInterval", prefs.keyInterval)
                .put("rotation", camera.streamRotation)
                .put("viewers", VideoHub.viewers.get()))
            .put("mjpeg", JSONObject()
                .put("viewers", StreamHub.viewers.get())
                .put("fps", String.format("%.1f", StreamHub.fps).toDouble())
                .put("quality", prefs.quality)
                .put("targetFps", prefs.fps))
            .put("power", JSONObject()
                .put("cameraFps", prefs.fps)
                .put("fpsRange", camera.appliedFpsRange ?: JSONObject.NULL)
                .put("highPerfWifi", prefs.highPerfWifi)
                .put("idleSleep", prefs.idleSleep)
                .put("idleAfterSec", prefs.idleAfterSec)
                .put("idle", prefs.idleSleep && !camera.encoderWanted && camera.enabled)
                .put("encoding", VideoHub.viewers.get() > 0 || camera.isRecording))

        return JSONObject()
            .put("ok", true)
            .put("running", isRunning)
            .put("cameraOn", camera.enabled)
            .put("bound", camera.bound)
            .put("url", urlNow())
            .put("ips", NetUtil.localIpv4().joinToString(","))
            .put("port", server.port)
            .put("viewers", server.viewers)
            .put("fps", String.format("%.1f", StreamHub.fps).toDouble())
            .put("targetFps", prefs.fps)
            .put("frameAgeMs", StreamHub.lastFrameAgeMs())
            .put("lens", camera.activeLens)
            .put("requestedLens", prefs.lens)
            .put("width", camera.frameWidth)
            .put("height", camera.frameHeight)
            .put("configWidth", prefs.width)
            .put("configHeight", prefs.height)
            .put("quality", prefs.quality)
            .put("rotation", prefs.rotation)
            .put("mirror", prefs.mirror)
            .put("stream", stream)
            .put("autoStart", prefs.autoStart)
            .put("motion", motion)
            .put("recording", recording)
            .put("torch", JSONObject().put("available", camera.torchAvailable).put("on", camera.torchOn))
            .put("talk", JSONObject()
                .put("enabled", prefs.talkEnabled)
                .put("active", talk.active)
                .put("volume", prefs.talkVolume)
                .put("systemVolume", talk.systemVolume)
                .put("kb", talk.totalBytes / 1024))
            .put("battery", battery)
            .put("storage", JSONObject()
                .put("freeMb", store.freeBytes() / (1024 * 1024))
                .put("events", store.count("events"))
                .put("snapshots", store.count("snapshots"))
                .put("videos", store.count("videos")))
            .put("uptime", if (startedAt > 0) (System.currentTimeMillis() - startedAt) / 1000 else 0)
            .put("error", camera.lastError ?: server.lastError ?: JSONObject.NULL)
    }

    override fun applyConfig(body: JSONObject): JSONObject {
        val applied = ArrayList<String>()
        var needRebind = false
        var needServerRestart = false

        fun has(k: String) = body.has(k) && !body.isNull(k)

        if (has("lens")) {
            val v = body.getString("lens")
            if (v != prefs.lens) { prefs.lens = v; needRebind = true; applied.add("lens") }
        }
        if (has("resolution")) {
            val parts = body.getString("resolution").lowercase().split("x")
            val w = parts.getOrNull(0)?.trim()?.toIntOrNull()
            val h = parts.getOrNull(1)?.trim()?.toIntOrNull()
            if (w != null && h != null) {
                if (w != prefs.width || h != prefs.height) {
                    prefs.width = w; prefs.height = h; needRebind = true; applied.add("resolution")
                }
            }
        }
        if (has("width")) {
            val v = body.getInt("width")
            if (v != prefs.width) { prefs.width = v; needRebind = true; applied.add("width") }
        }
        if (has("height")) {
            val v = body.getInt("height")
            if (v != prefs.height) { prefs.height = v; needRebind = true; applied.add("height") }
        }
        if (has("quality")) { prefs.quality = body.getInt("quality"); applied.add("quality") }
        if (has("fps")) {
            val v = body.getInt("fps").coerceIn(1, 30)
            if (v != prefs.fps) {
                prefs.fps = v
                // 카메라 촬영 속도 자체를 바꾸므로 세션을 다시 열어야 한다.
                needRebind = true
                applied.add("fps")
            }
        }
        if (has("highPerfWifi")) {
            val v = body.getBoolean("highPerfWifi")
            if (v != prefs.highPerfWifi) {
                prefs.highPerfWifi = v
                refreshWifiLock()
                applied.add("highPerfWifi")
            }
        }
        if (has("rotation")) {
            val v = ((body.getInt("rotation") % 360) + 360) % 360 / 90 * 90
            if (v != prefs.rotation) {
                prefs.rotation = v
                // H.264 는 회전을 MP4 헤더(tkhd 행렬)에 담으므로 스트림을 다시 열어야 한다.
                if (prefs.h264Enabled) needRebind = true
                applied.add("rotation")
            }
        }
        if (has("mirror")) { prefs.mirror = body.getBoolean("mirror"); applied.add("mirror") }
        if (has("motionEnabled")) { prefs.motionEnabled = body.getBoolean("motionEnabled"); applied.add("motionEnabled") }
        if (has("motionSensitivity")) { prefs.motionSensitivity = body.getInt("motionSensitivity"); applied.add("motionSensitivity") }
        if (has("motionCooldown")) { prefs.motionCooldown = body.getInt("motionCooldown"); applied.add("motionCooldown") }
        if (has("motionSaveShot")) { prefs.motionSaveShot = body.getBoolean("motionSaveShot"); applied.add("motionSaveShot") }
        if (has("idleSleep")) {
            val v = body.getBoolean("idleSleep")
            if (v != prefs.idleSleep) {
                prefs.idleSleep = v
                // 끄면 바로 인코더를 물리고, 켜면 다음 점검에서 절전으로 들어간다.
                if (!v) camera.requestEncoder() else busySince = System.currentTimeMillis()
                applied.add("idleSleep")
            }
        }
        if (has("idleAfterSec")) {
            prefs.idleAfterSec = body.getInt("idleAfterSec"); applied.add("idleAfterSec")
        }
        if (has("talkVolume")) {
            prefs.talkVolume = body.getInt("talkVolume")
            talk.setVolume(prefs.talkVolume)      // 폰의 미디어 볼륨을 바로 움직인다
            applied.add("talkVolume")
        }
        if (has("talkEnabled")) {
            prefs.talkEnabled = body.getBoolean("talkEnabled")
            if (!prefs.talkEnabled) talk.stop()
            applied.add("talkEnabled")
        }
        if (has("autoStart")) { prefs.autoStart = body.getBoolean("autoStart"); applied.add("autoStart") }
        if (has("maxEvents")) { prefs.maxEvents = body.getInt("maxEvents"); applied.add("maxEvents") }
        if (has("bitrateKbps")) {
            prefs.bitrateKbps = body.getInt("bitrateKbps")
            camera.applyBitrate()          // 재바인딩 없이 즉시 적용
            applied.add("bitrateKbps")
        }
        if (has("keyInterval")) {
            val v = body.getInt("keyInterval")
            if (v != prefs.keyInterval) { prefs.keyInterval = v; needRebind = true; applied.add("keyInterval") }
        }
        if (has("h264Enabled")) {
            val v = body.getBoolean("h264Enabled")
            if (v != prefs.h264Enabled) { prefs.h264Enabled = v; needRebind = true; applied.add("h264Enabled") }
        }
        if (has("port")) {
            val v = body.getInt("port")
            if (v != prefs.port) { prefs.port = v; needServerRestart = true; applied.add("port") }
        }

        if (needRebind) camera.rebind()
        if (needServerRestart) {
            // 포트를 바꾸면 현재 연결은 끊기고 새 주소로 다시 접속해야 한다.
            ui.postDelayed({
                server.stop()
                server.start(prefs.port)
                publicUrl = urlNow()
            }, 300)
        }

        return JSONObject()
            .put("ok", true)
            .put("applied", applied.joinToString(","))
            .put("rebound", needRebind)
            .put("serverRestarted", needServerRestart)
            .put("status", status())
    }

    override fun action(name: String, params: Map<String, String>): JSONObject {
        fun bool(key: String, def: Boolean = true): Boolean =
            params[key]?.let { it == "true" || it == "1" || it == "on" } ?: def

        val res = JSONObject().put("action", name)
        if (!camera.enabled && name in CAMERA_ACTIONS) {
            return res.put("ok", false)
                .put("error", "카메라가 꺼져 있습니다. 먼저 CCTV 를 켜세요")
                .put("status", status())
        }
        when (name) {
            "torch" -> {
                val err = camera.setTorch(bool("on"))
                res.put("ok", err == null); if (err != null) res.put("error", err)
            }
            "lens" -> {
                val v = params["lens"] ?: if (prefs.lens == "front") "back" else "front"
                prefs.lens = v
                camera.rebind()
                res.put("ok", true).put("lens", prefs.lens)
            }
            "zoom" -> {
                val v = params["value"]?.toFloatOrNull() ?: 0f
                val err = camera.setZoom(v)
                res.put("ok", err == null); if (err != null) res.put("error", err)
            }
            "snapshot" -> {
                val f = StreamHub.latest()
                if (f == null) {
                    res.put("ok", false).put("error", "아직 프레임이 없습니다")
                } else {
                    try {
                        val file = store.saveSnapshot(f.data)
                        store.prune("snapshots", prefs.maxEvents)
                        res.put("ok", true).put("name", file.name).put("url", "/media/snapshots/${file.name}")
                    } catch (t: Throwable) {
                        res.put("ok", false).put("error", "저장 실패: ${t.message}")
                    }
                }
            }
            "record" -> {
                val on = bool("on")
                val err = if (on) camera.startRecording() else camera.stopRecording()
                res.put("ok", err == null); if (err != null) res.put("error", err)
            }
            "restart" -> {
                camera.clearError()
                camera.rebind()
                res.put("ok", true)
            }
            // 패널이 H.264 를 열기 전에 절전 중인 인코더를 깨우는 용도.
            "prepare" -> {
                requestVideo(true)
                res.put("ok", true).put("preparing", !VideoHub.ready)
            }
            "clearError" -> {
                camera.clearError()
                res.put("ok", true)
            }
            "start" -> {
                val err = switchCamera(true)
                res.put("ok", err == null); if (err != null) res.put("error", err)
            }
            // 원격에서는 서비스를 끝내지 않는다. 끝내면 HTTP 서버도 함께 내려가
            // 다시 켤 방법이 없어진다. 완전 종료는 폰의 앱 버튼·알림에서만 한다.
            "stop" -> {
                val err = switchCamera(false)
                res.put("ok", err == null); if (err != null) res.put("error", err)
            }
            else -> res.put("ok", false).put("error", "알 수 없는 동작: $name")
        }
        res.put("status", status())
        return res
    }

    private var batteryCache: JSONObject? = null
    private var batteryAt = 0L

    @Synchronized
    private fun batteryInfo(): JSONObject {
        val cached = batteryCache
        if (cached != null && System.currentTimeMillis() - batteryAt < BATTERY_TTL_MS) return cached
        val fresh = readBattery()
        batteryCache = fresh
        batteryAt = System.currentTimeMillis()
        return fresh
    }

    private fun readBattery(): JSONObject {
        return try {
            val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            val plugged = (intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
            val temp = (intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0
            JSONObject()
                .put("percent", if (level >= 0 && scale > 0) level * 100 / scale else -1)
                .put("charging", plugged)
                .put("tempC", temp)
        } catch (t: Throwable) {
            JSONObject().put("percent", -1).put("charging", false).put("tempC", 0)
        }
    }
}
