package com.hdlee73.englishstudy.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.speech.tts.UtteranceProgressListener
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A natural-sounding English voice that runs on the phone (Kokoro through sherpa-onnx), used for the sentences read aloud in
 * Speaking practice instead of the phone's robotic system voice. The model (about 100 MB) is downloaded once; until then,
 * or when it fails, callers keep using the system voice. Utterances are played one after another; the listener is the same
 * [UtteranceProgressListener] the callers already use for the system voice.
 */
object NeuralTts {
    private const val URL = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kokoro-int8-en-v0_19.tar.bz2"
    private const val DIR = "tts-kokoro"
    private const val PREFS = "settings"
    private const val PREF_ON = "neuralTtsOn"
    private const val PREF_BUSY = "neuralTtsBusy"
    private val inFlight = AtomicInteger()

    /** Speaker numbers of kokoro-en-v0_19: 1 = af_bella (US woman), 5 = am_adam (US man), 7 = bf_emma (UK woman), 9 = bm_george (UK man). */
    const val SPEAKER_US = 1

    /** US voices offered in the settings: af_bella, af_sarah, af_nicole (women) and am_adam (man). */
    val US_VOICES = listOf("여성 1" to 1, "여성 2" to 3, "여성 3" to 2, "남성" to 5)

    fun usSpeaker(context: Context): Int =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("neuralTtsUs", SPEAKER_US)

    fun setUsSpeaker(context: Context, speaker: Int) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt("neuralTtsUs", speaker).apply()
    }

    /** Plain text for the voice: curly quotes, dashes, ellipses and markup characters make the phoneme conversion stumble. */
    internal fun clean(text: String): String = text
        .replace('\u2019', '\'').replace('\u2018', '\'').replace('\u201C', '"').replace('\u201D', '"')
        .replace("\u2026", ", ").replace(Regex("\\s*[\u2013\u2014]\\s*"), ", ")
        .replace(Regex("_{2,}"), ", ")
        .replace(Regex("[()\\[\\]{}<>*#/\\\\|~^`]"), " ")
        .replace(Regex("\\s+"), " ").replace(Regex("\\s+([.,!?;:])"), "$1").trim()
    const val SPEAKER_UK = 7

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "neural-tts").also { it.priority = Thread.NORM_PRIORITY + 1 } }
    private val token = AtomicInteger()
    private val lock = Any()
    @Volatile private var engine: OfflineTts? = null
    @Volatile private var track: AudioTrack? = null
    @Volatile var downloading = false
        private set
    /** 0..1 while [downloading]; the settings screen polls it. */
    @Volatile var progress = 0f
        private set
    @Volatile var lastError: String? = null
        private set

    private fun dir(context: Context) = File(context.applicationContext.filesDir, "models/$DIR")

    fun installed(context: Context): Boolean = File(dir(context), "ok").exists()

    fun enabled(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(PREF_ON, true)

    fun setEnabled(context: Context, on: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(PREF_ON, on).apply()
        if (!on) stop()
    }

    /** True when the natural voice can be used right now. */
    fun ready(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // The flag is raised while the model is working and lowered afterwards. Found raised in a fresh process, the app was killed
        // inside the native code last time: switch the natural voice off so it cannot crash the app again and again.
        if (prefs.getBoolean(PREF_BUSY, false) && inFlight.get() == 0) {
            prefs.edit().putBoolean(PREF_BUSY, false).putBoolean(PREF_ON, false).commit()
            lastError = "자연스러운 음성이 앱을 멈추게 해서 껐어요. 기기 기본 음성으로 읽어요."
        }
        return enabled(context) && installed(context)
    }

    /** Downloads and unpacks the voice model in the background (once). Safe to call repeatedly. */
    fun download(context: Context) {
        if (downloading || installed(context)) return
        downloading = true
        progress = 0f
        lastError = null
        val app = context.applicationContext
        Thread {
            try {
                val target = dir(app)
                val part = File(target.parentFile, "$DIR.part")
                part.deleteRecursively()
                part.mkdirs()
                val http = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
                http.newCall(Request.Builder().url(URL).header("User-Agent", "EngHub-Android").build()).execute().use { resp ->
                    if (!resp.isSuccessful) throw IllegalStateException("내려받기 실패 (HTTP ${resp.code})")
                    val body = resp.body ?: throw IllegalStateException("빈 응답입니다.")
                    val total = body.contentLength().coerceAtLeast(1L)
                    var done = 0L
                    // Count the compressed bytes as they are read, so the progress bar follows the download itself.
                    val counted = object : java.io.FilterInputStream(body.byteStream()) {
                        override fun read(): Int = super.read().also { if (it >= 0) done++ }
                        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) { done += it; progress = (done.toFloat() / total).coerceIn(0f, 0.99f) } }
                    }
                    TarArchiveInputStream(BZip2CompressorInputStream(BufferedInputStream(counted, 64 * 1024))).use { tar ->
                        var e = tar.nextTarEntry
                        while (e != null) {
                            // Drop the archive's top folder; keep the rest (model, voices, tokens, espeak-ng-data/...).
                            val rel = e.name.substringAfter('/', "")
                            if (rel.isNotEmpty() && !rel.contains("..")) {
                                val f = File(part, rel)
                                if (e.isDirectory) f.mkdirs()
                                else { f.parentFile?.mkdirs(); f.outputStream().use { tar.copyTo(it) } }
                            }
                            e = tar.nextTarEntry
                        }
                    }
                }
                if (!File(part, "model.int8.onnx").exists() || !File(part, "voices.bin").exists()) throw IllegalStateException("모델 파일을 찾지 못했습니다.")
                File(part, "ok").writeText("1")
                target.deleteRecursively()
                if (!part.renameTo(target)) throw IllegalStateException("모델 파일을 저장하지 못했습니다.")
                progress = 1f
            } catch (e: Throwable) {
                lastError = "자연스러운 음성 모델을 받지 못했어요: ${e.message}"
            } finally {
                downloading = false
            }
        }.start()
    }

    private fun load(context: Context): OfflineTts? = synchronized(lock) {
        engine?.let { return it }
        val d = dir(context)
        runCatching {
            OfflineTts(
                assetManager = null,
                config = OfflineTtsConfig(
                    model = OfflineTtsModelConfig(
                        kokoro = OfflineTtsKokoroModelConfig(
                            model = File(d, "model.int8.onnx").path,
                            voices = File(d, "voices.bin").path,
                            tokens = File(d, "tokens.txt").path,
                            dataDir = File(d, "espeak-ng-data").path,
                        ),
                        numThreads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4),
                        provider = "cpu",
                    ),
                    maxNumSentences = 1,
                )
            )
        }.getOrNull()?.also { engine = it }
    }

    /** Loads the model ahead of the first sentence (takes a second or two). */
    fun warmUp(context: Context) {
        if (!ready(context)) return
        val app = context.applicationContext
        worker.execute {
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            inFlight.incrementAndGet()
            prefs.edit().putBoolean(PREF_BUSY, true).commit()
            try { load(app) } finally { prefs.edit().putBoolean(PREF_BUSY, false).apply(); inFlight.decrementAndGet() }
        }
    }

    /** Stops what is being read and drops everything queued. */
    fun stop() {
        token.incrementAndGet()
        runCatching { track?.pause(); track?.flush() }
    }

    /**
     * Reads [text] aloud. With [flush] the sentence being read and the queue are dropped first. [listener] gets onStart (as soon as
     * work on it begins), then onDone, or onError when the voice could not be used (the caller then falls back to the system voice).
     */
    fun speak(context: Context, text: String, speaker: Int, speed: Float, id: String, flush: Boolean, listener: UtteranceProgressListener, leadSilenceMs: Int = 150): Boolean {
        if (!ready(context)) return false
        val app = context.applicationContext
        if (flush) stop()
        val mine = token.get()
        worker.execute {
            if (mine != token.get()) return@execute
            listener.onStart(id)
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            inFlight.incrementAndGet()
            prefs.edit().putBoolean(PREF_BUSY, true).commit()
            val tts = load(app)
            if (tts == null) { prefs.edit().putBoolean(PREF_BUSY, false).apply(); inFlight.decrementAndGet(); notifyError(listener, id); return@execute }
            var out: AudioTrack? = null
            var written = 0L
            try {
                val rate = tts.sampleRate()
                val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
                val t = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_FLOAT).build())
                    .setBufferSizeInBytes(maxOf(min, rate * 4))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                out = t
                track = t
                t.play()
                // Silence first: a speaker amplifier or Bluetooth link that is still waking up (or switching back from the
                // headset-microphone mode) swallows the first moments of sound, and this makes them silence instead of speech.
                val lead = FloatArray((rate * leadSilenceMs / 1000).coerceAtLeast(0))
                if (lead.isNotEmpty()) { t.write(lead, 0, lead.size, AudioTrack.WRITE_BLOCKING); written += lead.size }
                // Sentence by sentence (the first one starts playing while the next is being made). The callback variant of the
                // library is not used: it calls back into a Kotlin function object by name, which the release build's code shrinker
                // may have renamed, and a failed lookup in native code kills the whole app.
                for (sentence in clean(text).split(Regex("(?<=[.!?])\\s+")).map { it.trim() }.filter { it.any(Char::isLetterOrDigit) }) {
                    if (mine != token.get()) break
                    val audio = tts.generate(sentence, speaker, speed)
                    val samples = audio.samples
                    // Never hand the speaker anything beyond full scale (that is heard as crackling); a quiet voice is left as it is.
                    var peak = 0f
                    for (v in samples) { val a = if (v < 0) -v else v; if (a > peak) peak = a }
                    if (peak > 0.95f) { val g = 0.95f / peak; for (i in samples.indices) samples[i] *= g }
                    var off = 0
                    while (off < samples.size && mine == token.get()) {
                        val n = t.write(samples, off, samples.size - off, AudioTrack.WRITE_BLOCKING)
                        if (n <= 0) break
                        off += n
                    }
                    written += samples.size
                }
                if (mine == token.get()) {
                    // Let the last samples play out before reporting the end.
                    val deadline = System.currentTimeMillis() + 2_000L + written * 1000L / rate
                    while (mine == token.get() && t.playbackHeadPosition < written && System.currentTimeMillis() < deadline) Thread.sleep(20)
                    listener.onDone(id)
                }
            } catch (e: Throwable) {
                if (mine == token.get()) notifyError(listener, id)
            } finally {
                prefs.edit().putBoolean(PREF_BUSY, false).apply()
                inFlight.decrementAndGet()
                runCatching { out?.stop() }
                runCatching { out?.release() }
                if (track === out) track = null
            }
        }
        return true
    }

    @Suppress("DEPRECATION")
    private fun notifyError(listener: UtteranceProgressListener, id: String) = listener.onError(id)
}
