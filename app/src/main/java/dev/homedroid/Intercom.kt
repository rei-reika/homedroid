package dev.homedroid

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import org.json.JSONObject
import java.io.File

/**
 * Dashboard-to-phone audio intercom: receives voice recordings or audio clips uploaded from the
 * web dashboard and plays them through the phone's media loudspeaker.
 *
 * Endpoints:
 * - GET  /api/intercom/status
 * - POST /api/intercom/play   (raw audio body: webm/ogg/wav/mp3/m4a; optional ?volume=0..100&name=...)
 * - POST /api/intercom/stop
 * - POST /api/intercom/volume (JSON { "volumePct": 0..100 })
 */
class Intercom(private val ctx: Context) {
    private val lock = Any()
    private var player: MediaPlayer? = null
    private var activeFile: File? = null

    @Volatile private var playing = false
    @Volatile private var lastPlayedAt: Long = 0L
    @Volatile private var lastSource: String = ""

    fun handle(r: Request, seg: List<String>): Response = when {
        r.method == "GET" && (seg.isEmpty() || seg == listOf("status")) -> Response.json(status())
        r.method == "POST" && seg == listOf("play") -> playAudio(r)
        r.method == "POST" && seg == listOf("stop") -> {
            stopPlayback()
            Response.json(status())
        }
        r.method == "POST" && seg == listOf("volume") -> setVolume(r)
        else -> Response.error(404, "No such intercom endpoint")
    }

    private fun audioManager(): AudioManager? = ctx.getSystemService(AudioManager::class.java)

    private fun setVolume(r: Request): Response {
        val body = runCatching { r.json() }.getOrNull() ?: return Response.error(400, "Invalid JSON")
        val pct = body.optInt("volumePct", -1)
        if (pct !in 0..100) return Response.error(400, "volumePct must be between 0 and 100")
        applyVolumePct(pct)
        return Response.json(status())
    }

    private fun applyVolumePct(pct: Int) {
        val am = audioManager() ?: return
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val target = ((pct.coerceIn(0, 100) / 100.0) * max).toInt().coerceIn(0, max)
        runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0) }
    }

    private fun playAudio(r: Request): Response {
        val bytes = try {
            r.bodyUpTo(MAX_AUDIO_BYTES)
        } catch (_: PayloadTooLarge) {
            return Response.error(413, "Audio clip is larger than 10 MB")
        }
        if (bytes.isEmpty()) return Response.error(400, "Empty audio payload")

        val volParam = r.query["volume"]?.toIntOrNull()
        if (volParam != null) applyVolumePct(volParam)

        val contentType = (r.headers["content-type"] ?: "").lowercase()
        val ext = when {
            "wav" in contentType -> ".wav"
            "mpeg" in contentType || "mp3" in contentType -> ".mp3"
            "ogg" in contentType -> ".ogg"
            "mp4" in contentType || "m4a" in contentType || "aac" in contentType -> ".m4a"
            else -> ".webm"
        }
        val sourceName = r.query["name"]?.take(80)?.ifBlank { null } ?: "Voice message"

        val tmp = File(ctx.cacheDir, "intercom-${System.currentTimeMillis()}$ext")
        return try {
            tmp.writeBytes(bytes)
            startPlayer(tmp, sourceName)
            Response.json(status().put("bytes", bytes.size))
        } catch (e: Exception) {
            tmp.delete()
            Response.error(500, "Could not play audio on phone: ${e.message ?: "unknown error"}")
        }
    }

    private fun startPlayer(file: File, sourceName: String) {
        synchronized(lock) {
            releaseLocked()
            val mp = MediaPlayer()
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            mp.setDataSource(file.absolutePath)
            mp.setOnCompletionListener {
                synchronized(lock) { releaseLocked() }
            }
            mp.setOnErrorListener { _, _, _ ->
                synchronized(lock) { releaseLocked() }
                true
            }
            mp.prepare()
            mp.start()
            player = mp
            activeFile = file
            playing = true
            lastPlayedAt = System.currentTimeMillis()
            lastSource = sourceName
        }
    }

    fun stopPlayback() {
        synchronized(lock) { releaseLocked() }
    }

    fun stop() {
        stopPlayback()
    }

    private fun releaseLocked() {
        playing = false
        runCatching {
            player?.let {
                if (it.isPlaying) it.stop()
                it.reset()
                it.release()
            }
        }
        player = null
        runCatching { activeFile?.delete() }
        activeFile = null
    }

    private fun status(): JSONObject {
        val am = audioManager()
        val cur = am?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
        val max = (am?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15).coerceAtLeast(1)
        val pct = ((cur * 100.0) / max).toInt().coerceIn(0, 100)
        return JSONObject()
            .put("playing", playing)
            .put("volume", cur)
            .put("maxVolume", max)
            .put("volumePct", pct)
            .put("lastPlayedAt", lastPlayedAt)
            .put("lastSource", lastSource)
    }

    companion object {
        private const val MAX_AUDIO_BYTES = 10 * 1024 * 1024
    }
}
