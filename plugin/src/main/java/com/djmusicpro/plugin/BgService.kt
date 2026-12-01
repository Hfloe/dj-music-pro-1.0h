package com.djmusicpro.plugin

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import java.io.File
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Ajustes compartidos con el plugin (mismo proceso). */
object BgState {
    @Volatile var shakeEnabled = true
    @Volatile var invert = false
    @Volatile var threshold = 9f
    // mezcla automática con pantalla apagada
    @Volatile var autoMix = true
    @Volatile var fadeMs = 10000
    @Volatile var samplePath = ""
}

/**
 * Reproductor nativo en servicio de primer plano: toma el relevo de Godot cuando la app
 * pasa a segundo plano / pantalla apagada, y detecta sacudidas con el acelerómetro.
 */
class BgService : MediaSessionService(), SensorEventListener {
    private var session: MediaSession? = null
    private lateinit var sm: SensorManager
    private var registered = false
    private val grav = FloatArray(3)
    private var gravInit = false
    private var lastTs = 0L
    private var armed = true
    private var peaks = 0
    private var firstT = 0L
    private var firstDir = 1f
    private var lastShake = 0L

    // ---- mezcla automática (fundido cruzado) con pantalla apagada
    private lateinit var main: ExoPlayer
    private val handler = Handler(Looper.getMainLooper())
    private var ticking = false
    private var fader: ExoPlayer? = null
    private var mixing = false
    private var finishing = false
    private var mixStart = 0L
    private var mixDur = 1000L
    private var finishStart = 0L
    private var mixNext = -1
    private var baseVol = 1f
    private var sample: MediaPlayer? = null
    private val ticker = object : Runnable {
        override fun run() {
            try { tick() } catch (_: Exception) {}
            if (main.isPlaying || mixing) handler.postDelayed(this, 100) else ticking = false
        }
    }

    override fun onCreate() {
        super.onCreate()
        val player = ExoPlayer.Builder(this)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)   // mantiene la CPU despierta mientras suena
            .build()
        main = player
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                setShake(isPlaying && BgState.shakeEnabled)
                if (isPlaying) startTicker()
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (mixing && !finishing && !playWhenReady) cancelMix()
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (mixing && !finishing) cancelMix()
            }
        })
        session = MediaSession.Builder(this, player).build()
        sm = getSystemService(Context.SENSOR_SERVICE) as SensorManager
    }

    private fun setShake(on: Boolean) {
        if (on && !registered) {
            sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
                sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
                registered = true
                gravInit = false
                lastTs = 0L
            }
        } else if (!on && registered) {
            sm.unregisterListener(this)
            registered = false
        }
    }

    override fun onSensorChanged(e: SensorEvent) {
        // Godot invierte el signo de los ejes; aquí hacemos lo mismo para que "Invertir" valga igual en ambos modos
        val v = floatArrayOf(-e.values[0], -e.values[1], -e.values[2])
        if (!gravInit) { for (i in 0..2) grav[i] = v[i]; gravInit = true }
        val dt = if (lastTs == 0L) 0.02f else ((e.timestamp - lastTs) / 1e9f).coerceIn(0.005f, 0.1f)
        lastTs = e.timestamp
        val a = 1f - Math.exp((-dt / 0.2f).toDouble()).toFloat()
        for (i in 0..2) grav[i] += (v[i] - grav[i]) * a
        val lx = v[0] - grav[0]
        val ly = v[1] - grav[1]
        val lz = v[2] - grav[2]
        val mag = kotlin.math.sqrt(lx * lx + ly * ly + lz * lz)
        val now = SystemClock.elapsedRealtime()
        if (now - lastShake < 1200) return
        if (peaks > 0 && now - firstT > 700) peaks = 0
        val thr = BgState.threshold
        if (mag < thr * 0.5f) {
            armed = true
        } else if (mag >= thr && armed) {
            armed = false
            peaks++
            if (peaks == 1) {
                firstT = now
                firstDir = if (lx >= 0f) 1f else -1f
            } else {
                peaks = 0
                lastShake = now
                val dir = if (BgState.invert) -firstDir else firstDir
                val p = session?.player ?: return
                if (dir > 0) p.seekToNextMediaItem() else p.seekToPreviousMediaItem()
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    // ------------------------------------------------ mezcla automática
    private fun startTicker() {
        if (!ticking) {
            ticking = true
            handler.post(ticker)
        }
    }

    private fun tick() {
        val p = main
        if (!mixing) {
            if (!BgState.autoMix || !p.isPlaying) return
            if (p.repeatMode == Player.REPEAT_MODE_ONE) return
            val dur = p.duration
            if (dur == C.TIME_UNSET || dur <= 2000L) return
            val next = p.nextMediaItemIndex
            if (next == C.INDEX_UNSET) return
            val f = minOf(BgState.fadeMs.toLong(), (dur * 0.4).toLong())
            val rem = dur - p.currentPosition
            if (rem <= f && rem > 800L) startMix(next, rem)
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (!finishing) {
            val t = ((now - mixStart).toFloat() / mixDur).coerceIn(0f, 1f)
            main.volume = cos(t * PI / 2.0).toFloat() * baseVol
            fader?.volume = sin(t * PI / 2.0).toFloat() * baseVol
            if (t >= 0.97f) beginFinish()
        } else if ((main.currentMediaItemIndex == mixNext && main.isPlaying) || now - finishStart > 1500L) {
            endMix()
        }
    }

    private fun startMix(next: Int, remaining: Long) {
        baseVol = main.volume
        val f = ExoPlayer.Builder(this)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), false
            )
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
        f.setMediaItem(main.getMediaItemAt(next))
        f.volume = 0f
        f.prepare()
        f.play()
        fader = f
        mixNext = next
        mixing = true
        finishing = false
        mixStart = SystemClock.elapsedRealtime()
        mixDur = remaining.coerceAtLeast(1000L)
        playSample()
    }

    /** Casi al final: el reproductor principal salta a la siguiente canción, en el punto donde va el fundido. */
    private fun beginFinish() {
        finishing = true
        finishStart = SystemClock.elapsedRealtime()
        val pos = (fader?.currentPosition ?: 0L) + 150L
        main.volume = 0f
        fader?.volume = baseVol
        main.seekTo(mixNext, pos)
    }

    private fun endMix() {
        main.volume = baseVol
        fader?.run { stop(); release() }
        fader = null
        mixing = false
        finishing = false
    }

    private fun cancelMix() {
        if (!mixing) return
        main.volume = baseVol
        fader?.run { stop(); release() }
        fader = null
        mixing = false
        finishing = false
    }

    private fun playSample() {
        val path = BgState.samplePath
        if (path.isEmpty() || !File(path).exists()) return
        try {
            sample?.release()
            val mp = MediaPlayer()
            mp.setAudioAttributes(
                android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            mp.setDataSource(path)
            mp.setOnPreparedListener { it.start() }
            mp.setOnCompletionListener {
                it.release()
                if (sample === it) sample = null
            }
            mp.prepareAsync()
            sample = mp
        } catch (_: Exception) {
            sample = null
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        fader?.release()
        fader = null
        sample?.release()
        sample = null
        setShake(false)
        session?.run { player.release(); release() }
        session = null
        super.onDestroy()
    }
}
