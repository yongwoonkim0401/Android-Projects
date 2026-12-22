package com.steadyplayer.app

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink

/**
 * Decides whether hardware audio offload (the "battery saver") may be used *right now*.
 *
 * Offload only works when the phone's own audio chip drives the output (speaker, wired, USB).
 * With Android Auto the music is diverted into Android Auto's capture path, and with Bluetooth
 * it's re-encoded for the radio — opening an offloaded output there fails, and the player only
 * falls back to normal decoding after a gap. Seen in the field (2026-12-16, wireless Android
 * Auto): two InitializationExceptions + a rebuffer at the start of *every* song.
 *
 * So offload is on only when all three hold:
 *  1. the user enabled it (menu → 배터리 절약),
 *  2. media currently routes to a local output (checked whenever outputs change), and
 *  3. it hasn't already failed on the current output (an open failure blocks offload until the
 *     output changes or playback goes idle — no retry, so no gap at every song).
 */
class OffloadGuard(context: Context, private val player: ExoPlayer) : AnalyticsListener {

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())

    private var applied: Boolean? = null
    /** Route signature on which offload failed; offload stays off while the route is unchanged. */
    private var failedOnRoute: String? = null

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = onRouteMaybeChanged()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = onRouteMaybeChanged()
    }

    private var lastRouteLabel: String? = null

    /** Where media goes right now, in words ("스피커", "Android Auto/화면 공유", …). */
    val routeLabel: String? get() = lastRouteLabel

    /** Told whenever the media output changes; true = it now goes to the car (Android Auto). */
    var onRouteChanged: ((toCar: Boolean) -> Unit)? = null

    fun start() {
        audioManager.registerAudioDeviceCallback(deviceCallback, main)
        update()
    }

    fun stop() {
        audioManager.unregisterAudioDeviceCallback(deviceCallback)
    }

    /** Call when the user toggles the setting, or when playback was released after idling. */
    fun reset() {
        failedOnRoute = null
        update()
    }

    /** Re-check before songs start, too: some routes (Android Auto) don't announce a device. */
    fun update() {
        val route = currentRoute()
        val wanted = Prefs.offloadEnabled(appContext)
        val local = route.isNotEmpty() && route.all { it.type in LOCAL_TYPES }
        val signature = signature(route)
        if (failedOnRoute != null && failedOnRoute != signature) failedOnRoute = null
        val allow = wanted && local && failedOnRoute == null

        PlaybackStatus.offloadNote = when {
            !wanted -> null
            !local -> "출력(${label(route)})은 HW 디코딩 미지원"
            failedOnRoute != null -> "HW 디코딩 실패로 이 출력에선 끔"
            else -> null
        }

        val routeLabel = label(route)
        val changed = lastRouteLabel != null && routeLabel != lastRouteLabel
        lastRouteLabel = routeLabel
        if (changed) onRouteChanged?.invoke(route.any { it.type in CAR_TYPES })

        if (applied != allow) {
            applied = allow
            PlayerFactory.applyOffload(player, allow)
        }
    }

    private fun onRouteMaybeChanged() = update()

    /** Offloaded output failed to open: stop trying on this route (the player falls back to PCM). */
    override fun onAudioSinkError(eventTime: AnalyticsListener.EventTime, audioSinkError: Exception) {
        if (applied == true && audioSinkError is AudioSink.InitializationException) {
            failedOnRoute = signature(currentRoute())
            update()
        }
    }

    /** Output devices that media is routed to right now. */
    private fun currentRoute(): List<AudioDeviceInfo> {
        if (Build.VERSION.SDK_INT >= 33) {
            val attrs = android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            return runCatching { audioManager.getAudioDevicesForAttributes(attrs) }.getOrDefault(emptyList())
        }
        // Older Android can't ask "where does media go". Approximate: any Bluetooth / car /
        // projection output connected wins over the speaker (that's where the system routes music).
        val outs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
        val remote = outs.filter { it.type !in LOCAL_TYPES && it.type !in IGNORED_TYPES }
        return remote.ifEmpty { outs.filter { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER } }
    }

    private fun signature(route: List<AudioDeviceInfo>) =
        route.map { "${it.type}:${it.id}" }.sorted().joinToString(",")

    private fun label(route: List<AudioDeviceInfo>): String =
        if (route.isEmpty()) "알 수 없음" else route.joinToString("+") { typeLabel(it.type) }

    private fun typeLabel(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "스피커"
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "유선 이어폰"
        AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> "USB"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "블루투스"
        AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER,
        AudioDeviceInfo.TYPE_BLE_BROADCAST -> "블루투스 LE"
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "Android Auto/화면 공유"
        AudioDeviceInfo.TYPE_BUS -> "차량"
        AudioDeviceInfo.TYPE_HDMI -> "HDMI"
        else -> "기타($type)"
    }

    companion object {
        /** Where media goes while Android Auto is connected (phone projection / car head unit). */
        private val CAR_TYPES = setOf(
            AudioDeviceInfo.TYPE_REMOTE_SUBMIX,
            AudioDeviceInfo.TYPE_BUS,
        )

        /** Outputs driven directly by the phone's audio chip — offload can work here. */
        private val LOCAL_TYPES = setOf(
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_LINE_ANALOG,
            AudioDeviceInfo.TYPE_LINE_DIGITAL,
        )

        /** Always-present outputs that aren't where music goes (for the pre-Android 13 guess). */
        private val IGNORED_TYPES = setOf(
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
            AudioDeviceInfo.TYPE_TELEPHONY,
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE,
            AudioDeviceInfo.TYPE_FM,
            AudioDeviceInfo.TYPE_AUX_LINE,
            AudioDeviceInfo.TYPE_IP,
            // Listed permanently on many phones (screen recording); the open-failure guard still
            // catches Android Auto on these older versions after one attempt.
            AudioDeviceInfo.TYPE_REMOTE_SUBMIX,
        )
    }
}
