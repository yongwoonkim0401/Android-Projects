package com.example.androidcctv

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.util.Log

/**
 * 원격(보는 쪽) 브라우저 마이크 → 이 폰의 스피커. **한 방향**(내려 말하기)이다.
 * CCTV 폰의 마이크는 쓰지 않으므로 RECORD_AUDIO 권한도, 카메라 use case 추가도 없다.
 *
 * 브라우저가 8bit μ-law(G.711)로 줄여 0.2초씩 POST 하면 여기서 PCM16 으로 풀어
 * AudioTrack 에 그대로 밀어 넣는다. 코덱을 거치지 않아 지연이 짧고 구형 폰에서도 가볍다.
 * 16kHz 기준 16KB/s(128kbps)로 영상 스트림보다 작다.
 *
 * AudioTrack.write 는 버퍼가 찰 때까지 막히므로, 보내는 쪽이 너무 빠르면
 * 그 HTTP 스레드가 잠시 기다리며 자연스럽게 속도가 맞춰진다.
 */
class TalkPlayer(private val ctx: Context) {

    companion object {
        private const val TAG = "CctvTalk"

        /** 이 시간 동안 새 조각이 없으면 트랙을 닫는다(스피커 점유 해제). */
        private const val IDLE_MS = 2_000L

        /** μ-law 1바이트 → PCM16 샘플 하나 (ITU-T G.711) */
        private fun ulawToPcm(b: Byte): Short {
            val u = b.toInt().inv() and 0xFF
            val exponent = (u shr 4) and 0x07
            val mantissa = u and 0x0F
            var sample = ((mantissa shl 3) + 0x84) shl exponent
            sample -= 0x84
            return (if (u and 0x80 != 0) -sample else sample).toShort()
        }
    }

    private val lock = Object()
    private var track: AudioTrack? = null
    private var openRate = 0
    private var watchdog: Thread? = null

    @Volatile var lastAt = 0L; private set
    @Volatile var totalBytes = 0L; private set

    /** 스피커 음량 0~100 */
    @Volatile var volume = 80; private set

    /**
     * true 면 폰의 **미디어 볼륨** 자체를 움직인 것이고,
     * false 면 (방해금지 모드 등으로 막혀) 트랙 자체를 줄인 것이다.
     * 트랙만 줄이는 경우 폰 볼륨보다 크게는 못 키운다.
     */
    @Volatile var systemVolume = false; private set

    /**
     * 음량을 바꾼다. 폰의 미디어 볼륨을 직접 움직여야 실제로 더 크게 들린다.
     * (AudioTrack.setVolume 은 줄이기만 할 뿐 기기 볼륨 이상으로 키우지 못한다.)
     */
    fun setVolume(percent: Int) {
        val v = percent.coerceIn(0, 100)
        volume = v
        var viaSystem = false
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (am != null) {
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                if (max > 0) {
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, Math.round(max * v / 100f), 0)
                    viaSystem = true
                }
            }
        } catch (t: Throwable) {
            // 방해금지 모드에서는 SecurityException 이 난다. 그때는 트랙만 줄인다.
            Log.w(TAG, "미디어 볼륨 변경 실패", t)
        }
        systemVolume = viaSystem
        synchronized(lock) { applyGainLocked() }
    }

    private fun applyGainLocked() {
        val t = track ?: return
        try {
            t.setVolume(if (systemVolume) 1f else volume / 100f)
        } catch (ignored: Throwable) {
        }
    }

    /** 최근까지 소리가 들어오고 있으면 true */
    val active: Boolean
        get() = track != null && System.currentTimeMillis() - lastAt < IDLE_MS

    /**
     * μ-law 조각 하나를 재생한다.
     * @return 실패 사유(성공 시 null)
     */
    fun play(ulaw: ByteArray, sampleRate: Int): String? {
        if (ulaw.isEmpty()) return null
        val rate = sampleRate.coerceIn(8_000, 48_000)
        val pcm = ShortArray(ulaw.size)
        for (i in ulaw.indices) pcm[i] = ulawToPcm(ulaw[i])

        val t: AudioTrack
        synchronized(lock) {
            if (track != null && openRate != rate) closeLocked()   // 샘플레이트가 바뀌면 다시 연다
            if (track == null) {
                val opened = openLocked(rate) ?: return "스피커를 열 수 없습니다"
                track = opened
            }
            t = track!!
            lastAt = System.currentTimeMillis()
            totalBytes += ulaw.size
        }
        return try {
            t.write(pcm, 0, pcm.size)
            lastAt = System.currentTimeMillis()
            null
        } catch (e: Throwable) {
            Log.w(TAG, "재생 실패", e)
            "재생 실패: ${e.message}"
        }
    }

    /** 말하기를 끝냈을 때. 남은 소리를 버리고 스피커를 놓는다. */
    fun stop() {
        synchronized(lock) { closeLocked() }
    }

    private fun openLocked(rate: Int): AudioTrack? {
        return try {
            val min = AudioTrack.getMinBufferSize(
                rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            // 0.3초 정도만 담는다. 크게 잡으면 끊김에는 강하지만 그만큼 늦게 들린다.
            val size = maxOf(if (min > 0) min else 0, rate * 2 * 3 / 10)
            val t = AudioTrack(
                AudioAttributes.Builder()
                    // 통화(VOICE_CALL)로 두면 수화부로 나갈 수 있어 미디어로 재생한다.
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
                AudioFormat.Builder()
                    .setSampleRate(rate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
                size,
                AudioTrack.MODE_STREAM,
                AudioManager.AUDIO_SESSION_ID_GENERATE
            )
            t.play()
            openRate = rate
            track = t
            applyGainLocked()
            startWatchdogLocked()
            t
        } catch (e: Throwable) {
            Log.e(TAG, "AudioTrack 생성 실패", e)
            null
        }
    }

    /** 말하기를 끄지 않고 창을 닫아 버린 경우에도 스피커를 계속 잡고 있지 않도록. */
    private fun startWatchdogLocked() {
        if (watchdog != null) return
        val th = Thread({
            while (true) {
                try {
                    Thread.sleep(500)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return@Thread
                }
                synchronized(lock) {
                    if (track == null) return@Thread
                    if (System.currentTimeMillis() - lastAt > IDLE_MS) {
                        closeLocked()
                        return@Thread
                    }
                }
            }
        }, "cctv-talk-idle")
        th.isDaemon = true
        watchdog = th
        th.start()
    }

    private fun closeLocked() {
        val t = track ?: return
        track = null
        openRate = 0
        watchdog = null
        try {
            t.pause()
            t.flush()
        } catch (ignored: Throwable) {
        }
        try {
            t.stop()
        } catch (ignored: Throwable) {
        }
        try {
            t.release()
        } catch (ignored: Throwable) {
        }
    }
}
