// mob_kokoro plugin: Android bridge.
//
// One entry point for the NIF: callBridge(json) -> json. Commands:
//   load, unload, status                 the Kokoro engine (sherpa-onnx OfflineTts)
//   render, cancel                       render paragraphs to WAV files on one thread
//   player_open, player_append, player_play, player_pause, player_stop,
//   player_seek, player_seek_by, player_speed, player_state
//                                        Media3, through a MediaController bound to
//                                        MobKokoroPlaybackService
//
// Events go to the BEAM through nativeDeliver(json) as {mob_kokoro, Json}:
//   rendered, job_done, cancelled, error, playing, item, position, ended.
//
// The generated MobPluginBootstrap.registerAll calls register() (the C NIF
// caches this class while the app class loader is on the stack) and then
// setActivity().
package io.mob.kokoro

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

object MobKokoroBridge : io.mob.plugin.MobActivityAware {
    private const val TAG = "MobKokoro"
    private const val POSITION_MS = 250L

    @Volatile private var appContext: Context? = null

    // Engine state is touched only on the render thread (load/unload run there
    // too), so a render never sees the engine freed under it.
    private var tts: OfflineTts? = null
    @Volatile private var info: JSONObject? = null
    @Volatile private var currentJob: String? = null
    private val cancelled = ConcurrentHashMap.newKeySet<String>()
    private val nextSeq = AtomicLong(0)
    @Volatile private var cancelBefore = 0L
    private val renderer = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue()) { r ->
        Thread(r, "mob-kokoro-render")
    }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var controller: MediaController? = null

    // Sentence start offsets (ms) per playlist item id, from the render sidecars.
    // MobKokoroPlaybackService's SentencePlayer reads them so previous/next
    // (notification, headset, car) move by sentence.
    val sentenceStarts = ConcurrentHashMap<String, LongArray>()

    @JvmStatic external fun nativeRegister()
    @JvmStatic external fun nativeDeliver(json: ByteArray)

    @JvmStatic
    fun register() {
        nativeRegister()
    }

    override fun setActivity(activity: Activity) {
        appContext = activity.applicationContext
    }

    @JvmStatic
    fun callBridge(req: ByteArray): ByteArray {
        val reply = try {
            val o = JSONObject(String(req, Charsets.UTF_8))
            when (val cmd = o.getString("cmd")) {
                "load" -> onRenderThread { load(o) }
                "unload" -> onRenderThread { unload() }
                "status" -> status()
                "render" -> render(o)
                "cancel" -> cancel(o)
                else -> if (cmd.startsWith("player_")) player(cmd, o) else err("unknown_cmd: $cmd")
            }
        } catch (e: Throwable) {
            Log.e(TAG, "call failed", e)
            err(e.toString())
        }
        return reply.toString().toByteArray(Charsets.UTF_8)
    }

    private fun ok() = JSONObject().put("ok", true)
    private fun err(reason: String) = JSONObject().put("ok", false).put("error", reason)

    private fun deliver(event: JSONObject) {
        try {
            nativeDeliver(event.toString().toByteArray(Charsets.UTF_8))
        } catch (e: Throwable) {
            Log.e(TAG, "deliver failed", e)
        }
    }

    // ── engine ──────────────────────────────────────────────────────────────

    private fun <T> onRenderThread(f: () -> T): T = renderer.submit(f).get()

    private fun load(o: JSONObject): JSONObject {
        unload()
        val kokoro = OfflineTtsKokoroModelConfig(
            model = o.getString("model"),
            voices = o.getString("voices"),
            tokens = o.getString("tokens"),
            dataDir = o.optString("data_dir", ""),
            lexicon = o.optString("lexicon", ""),
            lang = o.optString("lang", ""),
        )
        val threads = o.optInt("threads", 2)
        val config = OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                kokoro = kokoro,
                numThreads = threads,
                debug = o.optBoolean("debug", false),
                provider = "cpu",
            ),
            maxNumSentences = 1,
            silenceScale = o.optDouble("silence_scale", 0.2).toFloat(),
        )
        val t0 = SystemClock.elapsedRealtime()
        val engine = OfflineTts(config = config)
        val loadMs = SystemClock.elapsedRealtime() - t0
        tts = engine
        val result = ok()
            .put("sample_rate", engine.sampleRate())
            .put("speakers", engine.numSpeakers())
            .put("threads", threads)
            .put("model", kokoro.model)
            .put("load_ms", loadMs)
            .put("memory", memory())
        info = result
        return result
    }

    private fun unload(): JSONObject {
        tts?.release()
        tts = null
        info = null
        return ok()
    }

    private fun status(): JSONObject =
        ok()
            .put("loaded", info != null)
            .put("engine", info ?: JSONObject.NULL)
            .put("current_job", currentJob ?: JSONObject.NULL)
            .put("queued_jobs", renderer.queue.size)
            .put("memory", memory())

    // VmRSS / VmHWM (peak) of this process, in kB, from /proc/self/status.
    private fun memory(): JSONObject {
        val m = JSONObject()
        try {
            File("/proc/self/status").forEachLine { line ->
                val key = line.substringBefore(':')
                if (key == "VmRSS" || key == "VmHWM") {
                    m.put(key, line.substringAfter(':').trim().substringBefore(' ').toLong())
                }
            }
        } catch (_: Exception) {
        }
        return m
    }

    // ── rendering ───────────────────────────────────────────────────────────

    private fun render(o: JSONObject): JSONObject {
        val job = o.getString("job")
        cancelled.remove(job)
        val spec = RenderSpec(
            job = job,
            seq = nextSeq.getAndIncrement(),
            outDir = File(o.getString("out_dir")),
            sid = o.optInt("sid", 0),
            speed = o.optDouble("speed", 1.0).toFloat(),
            sentenceGapMs = o.optInt("sentence_gap_ms", 0),
            paragraphTailMs = o.optInt("paragraph_tail_ms", 350),
            trim = o.optBoolean("trim", false),
            paragraphs = o.getJSONArray("paragraphs"),
        )
        renderer.execute { runJob(spec) }
        return ok().put("job", job).put("queued_jobs", renderer.queue.size)
    }

    // "*" cancels every job submitted so far: the running one and the queued ones.
    private fun cancel(o: JSONObject): JSONObject {
        val job = o.getString("job")
        if (job == "*") cancelBefore = nextSeq.get() else cancelled.add(job)
        return ok()
    }

    private fun isCancelled(s: RenderSpec) = s.job in cancelled || s.seq < cancelBefore

    private class RenderSpec(
        val job: String,
        val seq: Long,
        val outDir: File,
        val sid: Int,
        val speed: Float,
        val sentenceGapMs: Int,
        val paragraphTailMs: Int,
        // Cut each sentence's own leading and trailing silence, so the gap
        // between sentences and the item's tail are exactly what was asked.
        val trim: Boolean,
        val paragraphs: JSONArray,
    )

    private fun runJob(s: RenderSpec) {
        val engine = tts
        if (engine == null) {
            deliver(JSONObject().put("type", "error").put("job", s.job).put("reason", "not_loaded"))
            return
        }
        currentJob = s.job
        val sr = engine.sampleRate()
        val jobT0 = SystemClock.elapsedRealtime()
        var jobAudioMs = 0L
        var jobSynthMs = 0L
        var firstMs = -1L
        try {
            s.outDir.mkdirs()
            for (i in 0 until s.paragraphs.length()) {
                if (isCancelled(s)) {
                    deliver(JSONObject().put("type", "cancelled").put("job", s.job))
                    return
                }
                val p = s.paragraphs.getJSONObject(i)
                val id = p.getString("id")
                val sentences = p.getJSONArray("sentences")
                val part = File(s.outDir, "$id.wav.part")
                val timings = JSONArray()
                var paraSynthMs = 0L
                var stopped = false
                WavWriter(part, sr).use { w ->
                    for (k in 0 until sentences.length()) {
                        if (isCancelled(s)) {
                            stopped = true
                            break
                        }
                        val text = sentences.getString(k)
                        val startMs = w.frames * 1000 / sr
                        val t0 = SystemClock.elapsedRealtime()
                        val audio = engine.generate(text, s.sid, s.speed)
                        val synthMs = SystemClock.elapsedRealtime() - t0
                        val samples = if (s.trim) trimSilence(audio.samples, sr) else audio.samples
                        w.write(samples)
                        // Between sentences only: the item's tail follows the last.
                        if (!s.trim || k < sentences.length() - 1) w.silence(s.sentenceGapMs * sr / 1000)
                        paraSynthMs += synthMs
                        timings.put(
                            JSONObject()
                                .put("start_ms", startMs)
                                .put("audio_ms", samples.size * 1000L / sr)
                                .put("synth_ms", synthMs)
                                .put("chars", text.length)
                        )
                    }
                    // Per item: a chunk inside a paragraph needs no trailing pause.
                    w.silence(p.optInt("tail_ms", s.paragraphTailMs) * sr / 1000)
                }
                if (stopped) {
                    part.delete()
                    deliver(JSONObject().put("type", "cancelled").put("job", s.job))
                    return
                }
                val wav = File(s.outDir, "$id.wav")
                part.renameTo(wav)
                val paraAudioMs = wavDurationMs(wav, sr)
                File(s.outDir, "$id.json").writeText(
                    JSONObject().put("id", id).put("sample_rate", sr).put("audio_ms", paraAudioMs)
                        .put("sentences", timings).toString()
                )
                jobAudioMs += paraAudioMs
                jobSynthMs += paraSynthMs
                if (firstMs < 0) firstMs = SystemClock.elapsedRealtime() - jobT0
                deliver(
                    JSONObject().put("type", "rendered").put("job", s.job).put("id", id)
                        .put("index", i).put("path", wav.absolutePath)
                        .put("audio_ms", paraAudioMs).put("synth_ms", paraSynthMs)
                        .put("sentences", timings)
                )
            }
            deliver(
                JSONObject().put("type", "job_done").put("job", s.job)
                    .put("audio_ms", jobAudioMs).put("synth_ms", jobSynthMs)
                    .put("wall_ms", SystemClock.elapsedRealtime() - jobT0)
                    .put("first_paragraph_ms", firstMs)
                    .put("memory", memory())
            )
        } catch (e: Throwable) {
            Log.e(TAG, "render failed", e)
            deliver(JSONObject().put("type", "error").put("job", s.job).put("reason", e.toString()))
        } finally {
            currentJob = null
            cancelled.remove(s.job)
        }
    }

    private fun wavDurationMs(f: File, sr: Int) = (f.length() - 44) / 2 * 1000 / sr

    // Kokoro pads each sentence with its own silence (about 100–250 ms at the
    // end, varying by sentence). Cut it, keeping 20 ms before the first sound
    // and 60 ms after the last, so quiet onsets and endings ("s", a breath)
    // survive. All silence: returned as is.
    private fun trimSilence(x: FloatArray, sr: Int): FloatArray {
        val threshold = 0.008f
        var first = 0
        while (first < x.size && Math.abs(x[first]) < threshold) first++
        if (first == x.size) return x
        var last = x.size - 1
        while (last > first && Math.abs(x[last]) < threshold) last--
        val from = maxOf(0, first - sr * 20 / 1000)
        val to = minOf(x.size, last + 1 + sr * 60 / 1000)
        return x.copyOfRange(from, to)
    }

    // ── player ──────────────────────────────────────────────────────────────

    // Media3 controllers live on the main looper: every call goes through here.
    private fun <T> onMain(f: () -> T): T {
        val task = FutureTask(f)
        main.post(task)
        return task.get(10, TimeUnit.SECONDS)
    }

    private fun ensureController(): MediaController {
        controller?.let { return it }
        val ctx = appContext ?: throw IllegalStateException("no_context")
        val token = SessionToken(ctx, ComponentName(ctx, MobKokoroPlaybackService::class.java))
        val future = onMain { MediaController.Builder(ctx, token).buildAsync() }
        val c = future.get(10, TimeUnit.SECONDS)
        onMain { c.addListener(listener) }
        controller = c
        return c
    }

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            deliver(state(controller ?: return).put("type", "playing"))
            main.removeCallbacks(ticker)
            if (isPlaying) main.postDelayed(ticker, POSITION_MS)
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            deliver(state(controller ?: return).put("type", "item").put("reason", reason))
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED) {
                deliver(state(controller ?: return).put("type", "ended"))
            }
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            val c = controller ?: return
            deliver(state(c).put("type", "position"))
            if (c.isPlaying) main.postDelayed(this, POSITION_MS)
        }
    }

    private fun state(c: MediaController): JSONObject =
        JSONObject()
            .put("playing", c.isPlaying)
            .put("item", c.currentMediaItemIndex)
            .put("item_id", c.currentMediaItem?.mediaId ?: JSONObject.NULL)
            .put("ms", c.currentPosition)
            .put("duration_ms", c.duration)
            .put("count", c.mediaItemCount)
            .put("speed", c.playbackParameters.speed.toDouble())
            .put("state", c.playbackState)

    // Items: %{id, path, title?, sentences?: [start_ms, ...]}. The notification
    // shows the item title (default: the article title) and the optional subtitle.
    private fun mediaItems(items: JSONArray, title: String, subtitle: String): List<MediaItem> =
        (0 until items.length()).map { i ->
            val it = items.getJSONObject(i)
            val id = it.getString("id")
            it.optJSONArray("sentences")?.let { a ->
                sentenceStarts[id] = LongArray(a.length()) { k -> a.getLong(k) }
            }
            MediaItem.Builder()
                .setMediaId(id)
                .setUri(Uri.fromFile(File(it.getString("path"))))
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle(it.optString("title", title))
                        .setArtist(subtitle.ifEmpty { null })
                        .build()
                )
                .build()
        }

    private fun player(cmd: String, o: JSONObject): JSONObject {
        val c = ensureController()
        return onMain {
            when (cmd) {
                "player_open" -> {
                    sentenceStarts.clear()
                    c.setMediaItems(
                        mediaItems(o.getJSONArray("items"), o.optString("title", ""), o.optString("subtitle", "")),
                        o.optInt("start_item", 0),
                        o.optLong("start_ms", 0L)
                    )
                    c.prepare()
                }
                // Rendering finished more paragraphs. If the player already ran
                // off the end, continue with the first new one.
                "player_append" -> {
                    val before = c.mediaItemCount
                    c.addMediaItems(
                        mediaItems(o.getJSONArray("items"), o.optString("title", ""), o.optString("subtitle", ""))
                    )
                    if (c.playbackState == Player.STATE_ENDED && c.playWhenReady) {
                        c.seekTo(before, 0L)
                        c.prepare()
                        c.play()
                    }
                }
                "player_play" -> {
                    if (c.playbackState == Player.STATE_IDLE) c.prepare()
                    c.play()
                }
                "player_pause" -> c.pause()
                "player_stop" -> c.stop()
                "player_seek" -> c.seekTo(o.getInt("item"), o.getLong("ms"))
                // Keep the first `keep` items: what follows them changed.
                "player_trim" -> {
                    val keep = o.getInt("keep")
                    if (c.mediaItemCount > keep) c.removeMediaItems(keep, c.mediaItemCount)
                }
                "player_seek_by" -> {
                    val target = c.currentPosition + o.getLong("ms")
                    if (target < 0 && c.currentMediaItemIndex > 0) {
                        // Back across a paragraph boundary: into the previous file.
                        c.seekTo(c.currentMediaItemIndex - 1, 0L)
                    } else {
                        c.seekTo(c.currentMediaItemIndex, target.coerceAtLeast(0L))
                    }
                }
                "player_speed" -> c.setPlaybackSpeed(o.getDouble("speed").toFloat())
                // The same sentence moves the notification and headset buttons make.
                "player_next" -> c.seekToNext()
                "player_previous" -> c.seekToPrevious()
                "player_state" -> Unit
                else -> throw IllegalArgumentException("unknown_cmd: $cmd")
            }
            ok().put("state", state(c))
        }
    }
}
