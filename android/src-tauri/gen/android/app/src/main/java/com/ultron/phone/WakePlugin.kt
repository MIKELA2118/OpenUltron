package com.ultron.phone

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.view.WindowManager
import app.tauri.PermissionState
import app.tauri.annotation.Command
import app.tauri.annotation.InvokeArg
import app.tauri.annotation.Permission
import app.tauri.annotation.PermissionCallback
import app.tauri.annotation.TauriPlugin
import app.tauri.plugin.Invoke
import app.tauri.plugin.JSObject
import app.tauri.plugin.Plugin
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.sqrt

private const val RATE = 16000
private const val CLIPS = 5

@InvokeArg
class WakeArgs {
    var threshold: Float = 0.3f // how alike the voice must be to the owner's
}

@InvokeArg
class EnrollArgs {
    var index: Int = 0
}

/**
 * Hands-free "Ultron" while the app is on screen, and the owner's voice. Both run on the
 * phone (sherpa-onnx); no sound leaves it. wait: resolves when the word is heard (from
 * the owner, if a voice was learned) or when cancel is called. enroll: one spoken clip;
 * after CLIPS of them the voiceprint is saved. A voice check is a convenience, not a
 * lock: a recording of the owner passes it.
 */
@TauriPlugin(
    permissions = [Permission(strings = [Manifest.permission.RECORD_AUDIO], alias = "microphone")]
)
class WakePlugin(private val activity: Activity) : Plugin(activity) {
    @Volatile private var generation = 0
    @Volatile private var listener: Thread? = null
    private val clips = arrayOfNulls<FloatArray>(CLIPS)
    private val printFile get() = File(activity.filesDir, "owner.voice")

    private val spotter by lazy {
        KeywordSpotter(
            activity.assets,
            KeywordSpotterConfig(
                featConfig = FeatureConfig(sampleRate = RATE, featureDim = 80),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = "wake/encoder.onnx",
                        decoder = "wake/decoder.onnx",
                        joiner = "wake/joiner.onnx",
                    ),
                    tokens = "wake/tokens.txt",
                    modelType = "zipformer2",
                ),
                keywordsFile = "wake/keywords.txt",
            ),
        )
    }
    private val voices by lazy {
        SpeakerEmbeddingExtractor(activity.assets, SpeakerEmbeddingExtractorConfig(model = "wake/speaker.onnx", numThreads = 2))
    }

    @Command
    fun status(invoke: Invoke) {
        val out = JSObject()
        out.put("enrolled", printFile.exists())
        invoke.resolve(out)
    }

    @Command
    fun forget(invoke: Invoke) {
        printFile.delete()
        clips.fill(null)
        invoke.resolve()
    }

    @Command
    fun cancel(invoke: Invoke) {
        generation++
        keepScreenOn(false)
        // Answer only once the microphone is free: Android's recognizer hears silence while we hold it.
        val busy = listener
        Thread {
            busy?.join(1500)
            invoke.resolve()
        }.start()
    }

    @Command
    fun wait(invoke: Invoke) = withMic(invoke, "waitAllowed") { startWaiting(invoke) }

    @Command
    fun enroll(invoke: Invoke) = withMic(invoke, "enrollAllowed") { startEnroll(invoke) }

    private fun withMic(invoke: Invoke, callback: String, run: () -> Unit) {
        if (getPermissionState("microphone") == PermissionState.GRANTED) run()
        else requestPermissionForAlias("microphone", invoke, callback)
    }

    @PermissionCallback
    private fun waitAllowed(invoke: Invoke) {
        if (getPermissionState("microphone") == PermissionState.GRANTED) startWaiting(invoke)
        else invoke.reject("Microphone permission denied")
    }

    @PermissionCallback
    private fun enrollAllowed(invoke: Invoke) {
        if (getPermissionState("microphone") == PermissionState.GRANTED) startEnroll(invoke)
        else invoke.reject("Microphone permission denied")
    }

    private fun startWaiting(invoke: Invoke) {
        val threshold = invoke.parseArgs(WakeArgs::class.java).threshold
        val mine = ++generation
        keepScreenOn(true)
        listener = Thread {
            try {
                val owner = loadPrint()
                val stream = spotter.createStream()
                val recent = FloatArray(RATE * 2) // the last 2 s, for the voice check
                var at = 0
                var result: JSObject? = null
                record({ mine == generation && result == null }) { chunk ->
                    for (x in chunk) recent[at++ % recent.size] = x
                    stream.acceptWaveform(chunk, RATE)
                    while (spotter.isReady(stream)) {
                        spotter.decode(stream)
                        if (spotter.getResult(stream).keyword.isNotEmpty()) {
                            spotter.reset(stream)
                            val start = if (at > recent.size) at else 0
                            val heard = FloatArray(minOf(at, recent.size)) { recent[(start + it) % recent.size] }
                            val score = if (owner == null) null else dot(embed(trim(heard)), owner)
                            val out = JSObject()
                            out.put("heard", true)
                            out.put("owner", score == null || score >= threshold)
                            if (score != null) out.put("score", score.toDouble())
                            result = out
                            break
                        }
                    }
                }
                stream.release()
                // the microphone is closed by now, so Android's recognizer can have it
                invoke.resolve(result ?: JSObject().apply { put("heard", false) })
            } catch (e: Throwable) {
                invoke.reject("Wake word: ${e.message}")
            }
        }.also { it.start() }
    }

    private fun startEnroll(invoke: Invoke) {
        val index = invoke.parseArgs(EnrollArgs::class.java).index
        if (index !in 0 until CLIPS) return invoke.reject("Bad clip number")
        val mine = ++generation
        Thread {
            try {
                val clip = FloatArray(RATE * 3)
                var n = 0
                record({ mine == generation && n < clip.size }) { chunk ->
                    for (x in chunk) if (n < clip.size) clip[n++] = x
                }
                if (n < clip.size) return@Thread invoke.reject("Cancelled")
                val speech = trim(clip)
                if (speech.size < RATE / 2 || speech.maxOf { kotlin.math.abs(it) } < 0.02f) {
                    return@Thread invoke.reject("I didn't hear you. Say it louder.")
                }
                clips[index] = embed(speech)
                if (index == CLIPS - 1) {
                    if (clips.any { it == null }) return@Thread invoke.reject("Start again from the first clip")
                    val mean = FloatArray(clips[0]!!.size) { i -> clips.sumOf { it!![i].toDouble() }.toFloat() }
                    savePrint(unit(mean))
                    clips.fill(null)
                }
                invoke.resolve()
            } catch (e: Throwable) {
                invoke.reject("Voice learning: ${e.message}")
            }
        }.start()
    }

    @SuppressLint("MissingPermission") // every caller has asked first
    private fun record(go: () -> Boolean, use: (FloatArray) -> Unit) {
        val size = maxOf(AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), RATE)
        val mic = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size)
        try {
            check(mic.state == AudioRecord.STATE_INITIALIZED) { "the microphone is busy" }
            mic.startRecording()
            val buf = ShortArray(RATE / 10)
            while (go()) {
                val n = mic.read(buf, 0, buf.size)
                check(n >= 0) { "microphone error $n" }
                use(FloatArray(n) { buf[it] / 32768f })
            }
        } finally {
            mic.release()
        }
    }

    /** Cut the quiet ends off: silence would be judged as part of the voice. */
    private fun trim(x: FloatArray): FloatArray {
        val frame = RATE / 50
        val rms = FloatArray(x.size / frame) { f ->
            var s = 0f
            for (i in f * frame until (f + 1) * frame) s += x[i] * x[i]
            sqrt(s / frame)
        }
        val floor = (rms.maxOrNull() ?: return x) * 0.15f
        val first = rms.indexOfFirst { it > floor }
        val last = rms.indexOfLast { it > floor }
        return if (first < 0) x else x.copyOfRange(first * frame, (last + 1) * frame)
    }

    private fun embed(x: FloatArray): FloatArray {
        val s = voices.createStream()
        try {
            s.acceptWaveform(x, RATE)
            s.inputFinished()
            check(voices.isReady(s)) { "too short to recognise" }
            return unit(voices.compute(s))
        } finally {
            s.release()
        }
    }

    private fun unit(v: FloatArray): FloatArray {
        val n = sqrt(dot(v, v))
        return FloatArray(v.size) { v[it] / n }
    }

    private fun dot(a: FloatArray, b: FloatArray): Float {
        var s = 0f
        for (i in a.indices) s += a[i] * b[i]
        return s
    }

    private fun savePrint(v: FloatArray) {
        val b = ByteBuffer.allocate(v.size * 4)
        v.forEach { b.putFloat(it) }
        printFile.writeBytes(b.array())
    }

    private fun loadPrint(): FloatArray? {
        if (!printFile.exists()) return null
        val b = ByteBuffer.wrap(printFile.readBytes())
        return FloatArray(b.remaining() / 4) { b.float }
    }

    private fun keepScreenOn(on: Boolean) = activity.runOnUiThread {
        if (on) activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onDestroy() {
        generation++
        super.onDestroy()
    }
}
