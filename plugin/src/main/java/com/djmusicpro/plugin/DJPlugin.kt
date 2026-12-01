package com.djmusicpro.plugin

import android.content.ComponentName
import android.content.ContentValues
import android.content.Intent
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import org.godotengine.godot.Godot
import org.godotengine.godot.plugin.GodotPlugin
import org.godotengine.godot.plugin.SignalInfo
import org.godotengine.godot.plugin.UsedByGodot
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

class DJPlugin(godot: Godot) : GodotPlugin(godot) {
    private var controller: MediaController? = null
    private var connecting = false
    private val waiting = mutableListOf<(MediaController) -> Unit>()
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    override fun getPluginName() = "DJPlugin"

    override fun getPluginSignals(): Set<SignalInfo> = setOf(
        SignalInfo("tts_done", String::class.java, Boolean::class.javaObjectType),
        SignalInfo("export_done", Boolean::class.javaObjectType, String::class.java),
        SignalInfo("bg_stopped", Int::class.javaObjectType, Int::class.javaObjectType, Boolean::class.javaObjectType)
    )

    // ------------------------------------------------ segundo plano
    private fun withController(block: (MediaController) -> Unit) {
        controller?.let { block(it); return }
        waiting.add(block)
        if (connecting) return
        val ctx = activity ?: return
        connecting = true
        val token = SessionToken(ctx, ComponentName(ctx, BgService::class.java))
        val f = MediaController.Builder(ctx, token).buildAsync()
        f.addListener({
            val c = f.get()
            controller = c
            connecting = false
            waiting.toList().forEach { it(c) }
            waiting.clear()
        }, ContextCompat.getMainExecutor(ctx))
    }

    @UsedByGodot
    fun warmUp() = runOnUiThread { withController { } }

    /** Todas las canciones MP3 que Android tiene indexadas (memoria, SD, Telegram, WhatsApp...).
     *  Cada línea: ruta \t fecha_modificación(seg) \t duración(ms). */
    @UsedByGodot
    fun scanAudio(): Array<String> {
        val ctx = activity ?: return emptyArray()
        val out = ArrayList<String>()
        try {
            val uri = if (Build.VERSION.SDK_INT >= 29)
                MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
            else MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            val proj = arrayOf(
                MediaStore.Audio.Media.DATA,
                MediaStore.Audio.Media.DATE_MODIFIED,
                MediaStore.Audio.Media.DURATION
            )
            ctx.contentResolver.query(uri, proj, MediaStore.Audio.Media.DATA + " LIKE ?", arrayOf("%.mp3"), null)?.use { c ->
                while (c.moveToNext()) {
                    val path = c.getString(0) ?: continue
                    out.add(path + "\t" + c.getLong(1) + "\t" + c.getLong(2))
                }
            }
        } catch (_: Exception) {
        }
        return out.toTypedArray()
    }

    @UsedByGodot
    fun startBackground(
        paths: Array<String>, index: Int, positionMs: Int, volume: Float,
        shakeOn: Boolean, invert: Boolean, repeat: Int, shuffle: Boolean, threshold: Float
    ) {
        BgState.shakeEnabled = shakeOn
        BgState.invert = invert
        BgState.threshold = threshold
        runOnUiThread {
            withController { c ->
                val items = paths.map {
                    MediaItem.Builder().setUri(Uri.fromFile(File(it)))
                        .setMediaMetadata(MediaMetadata.Builder().setTitle(File(it).nameWithoutExtension).build())
                        .build()
                }
                c.setMediaItems(items, index, positionMs.toLong())
                c.repeatMode = when (repeat) {
                    1 -> Player.REPEAT_MODE_ALL
                    2 -> Player.REPEAT_MODE_ONE
                    else -> Player.REPEAT_MODE_OFF
                }
                c.shuffleModeEnabled = shuffle
                c.volume = volume
                c.prepare()
                c.play()
            }
        }
    }

    /** Mezcla automática con pantalla apagada: fundido en los últimos segundos y sonido del sampler. */
    @UsedByGodot
    fun setMixConfig(autoMix: Boolean, fadeSecs: Int, samplePath: String) {
        BgState.autoMix = autoMix
        BgState.fadeMs = fadeSecs.coerceIn(3, 20) * 1000
        BgState.samplePath = samplePath
    }

    @UsedByGodot
    fun stopBackground() {
        runOnUiThread {
            withController { c ->
                if (c.mediaItemCount == 0) {
                    emitSignal("bg_stopped", -1, 0, false)
                } else {
                    val i = c.currentMediaItemIndex
                    val p = c.currentPosition.toInt()
                    val playing = c.playWhenReady && c.playbackState != Player.STATE_ENDED
                    c.pause()
                    c.clearMediaItems()
                    emitSignal("bg_stopped", i, p, playing)
                }
            }
        }
    }

    // ------------------------------------------------ voz (TTS a archivo)
    @UsedByGodot
    fun synthesizeToFile(text: String, path: String, pitch: Float, rate: Float) {
        runOnUiThread {
            val ctx = activity ?: return@runOnUiThread
            fun go(t: TextToSpeech) {
                t.setPitch(pitch)
                t.setSpeechRate(rate)
                t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) { emitSignal("tts_done", path, true) }
                    @Deprecated("Deprecated in Java")
                    override fun onError(id: String?) { emitSignal("tts_done", path, false) }
                })
                val r = t.synthesizeToFile(text, null, File(path), "dj")
                if (r != TextToSpeech.SUCCESS) emitSignal("tts_done", path, false)
            }
            val existing = tts
            if (existing != null && ttsReady) {
                go(existing)
            } else {
                tts = TextToSpeech(ctx) { status ->
                    if (status == TextToSpeech.SUCCESS) {
                        ttsReady = true
                        tts?.language = Locale("es")
                        tts?.let { go(it) }
                    } else {
                        emitSignal("tts_done", path, false)
                    }
                }
            }
        }
    }

    // ------------------------------------------------ exportar (WAV -> M4A) y compartir
    @UsedByGodot
    fun exportVoice(wavPath: String, name: String, share: Boolean) {
        Thread {
            try {
                val out = File(File(wavPath).parentFile, "$name.m4a")
                wavToM4a(File(wavPath), out)
                if (share) {
                    runOnUiThread {
                        shareFile(out)
                        emitSignal("export_done", true, "Listo para compartir")
                    }
                } else {
                    val ok = saveToMusic(out, "$name.m4a")
                    emitSignal("export_done", ok, if (ok) "Guardado en Música/DJMusicPro" else "No se pudo guardar (requiere Android 10+)")
                }
            } catch (e: Exception) {
                emitSignal("export_done", false, "Error: ${e.message}")
            }
        }.start()
    }

    private fun shareFile(file: File) {
        val act = activity ?: return
        val uri = FileProvider.getUriForFile(act, "${act.packageName}.djfileprovider", file)
        val i = Intent(Intent.ACTION_SEND).apply {
            type = "audio/mp4"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        act.startActivity(Intent.createChooser(i, "Compartir audio"))
    }

    private fun saveToMusic(file: File, displayName: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val ctx = activity ?: return false
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, "audio/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Music/DJMusicPro")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = ctx.contentResolver
        val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values) ?: return false
        resolver.openOutputStream(uri)?.use { o -> file.inputStream().use { it.copyTo(o) } }
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        return true
    }

    /** Codifica un WAV PCM 16 bits (cabecera de 44 bytes, como lo guarda Godot) a AAC en contenedor M4A. */
    private fun wavToM4a(wav: File, out: File) {
        val raf = RandomAccessFile(wav, "r")
        val header = ByteArray(44)
        raf.readFully(header)
        val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val channels = bb.getShort(22).toInt()
        val rate = bb.getInt(24)
        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        val muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var track = -1
        var muxStarted = false
        val info = MediaCodec.BufferInfo()
        val buf = ByteArray(4096)
        var inputDone = false
        var outputDone = false
        var ptsUs = 0L
        while (!outputDone) {
            if (!inputDone) {
                val i = codec.dequeueInputBuffer(10000)
                if (i >= 0) {
                    val ib = codec.getInputBuffer(i)!!
                    ib.clear()
                    val n = raf.read(buf, 0, minOf(buf.size, ib.capacity()))
                    if (n <= 0) {
                        codec.queueInputBuffer(i, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        ib.put(buf, 0, n)
                        codec.queueInputBuffer(i, 0, n, ptsUs, 0)
                        ptsUs += n * 1_000_000L / (rate.toLong() * channels * 2)
                    }
                }
            }
            val o = codec.dequeueOutputBuffer(info, 10000)
            if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                track = muxer.addTrack(codec.outputFormat)
                muxer.start()
                muxStarted = true
            } else if (o >= 0) {
                val ob = codec.getOutputBuffer(o)!!
                if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0
                if (info.size > 0 && muxStarted) {
                    ob.position(info.offset)
                    ob.limit(info.offset + info.size)
                    muxer.writeSampleData(track, ob, info)
                }
                codec.releaseOutputBuffer(o, false)
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
            }
        }
        codec.stop(); codec.release()
        if (muxStarted) muxer.stop()
        muxer.release()
        raf.close()
    }
}
