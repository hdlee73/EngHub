package com.hdlee73.englishstudy.speaking.speech

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.SoundPool
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.media.AudioAttributes
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.os.SystemClock
import android.speech.tts.Voice
import com.hdlee73.englishstudy.tts.NeuralTts
import androidx.core.content.ContextCompat
import com.hdlee73.englishstudy.R
import com.hdlee73.englishstudy.speaking.model.BluetoothChoice
import com.hdlee73.englishstudy.speaking.model.VoiceAccent
import java.util.Locale
import android.bluetooth.BluetoothManager

class SpeechEngine(
    context: Context,
    private val onPromptFinished: () -> Unit,
    private val onRecognizerReady: () -> Unit,
    private val onPartialResult: (List<String>) -> Unit,
    private val onResult: (List<String>) -> Unit,
    private val onUnavailable: (String) -> Unit,
    private val onBluetoothDevicesChanged: (List<BluetoothChoice>) -> Unit,
    private val onNotice: (String) -> Unit,
    /** Every chunk of the app-owned microphone input, for the recording button. */
    private val recordingTee: (ByteArray, Int) -> Unit,
    private val isRecording: () -> Boolean,
    private val onInputDeviceChanged: (String) -> Unit
) {
    private data class PendingPrompt(
        val text: String,
        val korean: Boolean,
        val accent: VoiceAccent
    )

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    var outdoorAudio: Boolean = false
    private var recordingNoticeShown = false
    var phoneMic: Boolean = false
    /** When a Bluetooth headset (not a watch) is connected it is always the microphone, whatever [phoneMic] says. */
    var headsetMicAlways: Boolean = true
    /** Empty = automatic. Otherwise the address of the headset chosen in settings. */
    var bluetoothInputAddress: String = ""
    /**
     * Biasing strings nudge the recognizer toward the expected sentence. This is what
     * keeps recognition usable with a noisy or narrow-band (Bluetooth) microphone,
     * but it can also "correct" a mispronounced word, so STRICT turns it off.
     */
    var biasTowardExpected: Boolean = false
    var recognitionLanguage: String = "en-US"
    private var injectionFailed = false
    private var outdoorSource: OutdoorAudioSource? = null
    private var recognitionGeneration = 0L
    private var promptVersion = 0L
    private var currentPromptId: String? = null
    private var ttsReady = false
    private var acceptingRecognitionResults = false
    private var recognitionStarting = false
    private var bluetoothRouteActive = false
    private var communicationRouteActive = false
    private val streamsMutedForRecognition = mutableSetOf<Int>()
    private var pendingListen: Runnable? = null
    private var pendingReadyTimeout: Runnable? = null
    private var pendingPrompt: PendingPrompt? = null
    private var pendingSpeak: Runnable? = null
    private var promptWatchdog: Runnable? = null
    @Volatile private var promptStarted = false
    private var appliedVoiceKey: String? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val outputWarmer = OutputWarmer()
    private val chimeAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()
    // Decoded once up front: MediaPlayer.create() on every correct answer decoded the file
    // synchronously and opened a new output stream each time, which delayed the chime.
    private val soundPool = SoundPool.Builder().setMaxStreams(1).setAudioAttributes(chimeAttributes).build()
    @Volatile private var successSoundId = 0
    private val successSoundMillis = rawWavMillis(context, R.raw.result_success) ?: 700L
    private var pendingChime: Runnable? = null
    private var chimeToken = 0L
    private lateinit var tts: TextToSpeech
    private lateinit var promptListener: UtteranceProgressListener
    /** Set when the natural voice failed once: the rest of the session uses the system voice. */
    private var neuralFailed = false
    private var recognizer = if (SpeechRecognizer.isRecognitionAvailable(context)) SpeechRecognizer.createSpeechRecognizer(context) else null

    init {
        soundPool.setOnLoadCompleteListener { _, id, status -> if (status == 0) successSoundId = id }
        runCatching { soundPool.load(appContext, R.raw.result_success, 1) }
        if (Build.VERSION.SDK_INT >= 29) audioManager?.setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_ALL)
        tts = TextToSpeech(context.applicationContext) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (ttsReady) {
                tts.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                tts.setPitch(1f)
                pendingPrompt?.also { prompt ->
                    pendingPrompt = null
                    speakNow(prompt, 0)
                }
            } else {
                pendingPrompt = null
                mainHandler.post { onUnavailable("음성 합성 엔진을 준비하지 못했습니다.") }
            }
        }
        promptListener = object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) { if (utteranceId != null && utteranceId == currentPromptId) promptStarted = true }
            override fun onDone(utteranceId: String?) {
                // Bluetooth media playback can finish at the TTS engine slightly before
                // the headset has rendered its final audio frames. Leave a short tail
                // before switching the same device into communication/microphone mode.
                mainHandler.postDelayed({
                    if (utteranceId != null && utteranceId == currentPromptId) {
                        outputWarmer.stop()
                        onPromptFinished()
                    }
                }, 300L)
            }
            @Deprecated("Deprecated in Java") override fun onError(utteranceId: String?) {
                mainHandler.post { if (utteranceId != null && utteranceId == currentPromptId) onUnavailable("예문 음성을 재생하지 못했습니다. 휴대전화의 미디어 음량과 TTS 설정을 확인해 주세요.") }
            }
        }
        tts.setOnUtteranceProgressListener(promptListener)
        NeuralTts.warmUp(appContext)
    }

    private fun listener(generation: Long) = object : RecognitionListener {
            override fun onResults(results: Bundle) {
                if (generation != recognitionGeneration || !acceptingRecognitionResults) return
                acceptingRecognitionResults = false
                recognitionStarting = false
                closeOutdoorInput()
                val matches = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                onResult(matches.orEmpty())
            }
            override fun onError(error: Int) {
                if (generation != recognitionGeneration || (!acceptingRecognitionResults && !recognitionStarting)) return
                acceptingRecognitionResults = false
                recognitionStarting = false
                if (outdoorSource != null) injectionFailed = true
                closeOutdoorInput()
                if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) onUnavailable("마이크 권한이 필요합니다.")
                else onResult(emptyList())
            }
            override fun onReadyForSpeech(params: Bundle?) {
                if (generation != recognitionGeneration || !recognitionStarting) return
                pendingReadyTimeout?.let(mainHandler::removeCallbacks)
                pendingReadyTimeout = null
                recognitionStarting = false
                acceptingRecognitionResults = true
                onRecognizerReady()
            }
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onPartialResults(partialResults: Bundle?) {
                if (generation != recognitionGeneration || !acceptingRecognitionResults) return
                onPartialResult(partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty())
            }
            override fun onSegmentResults(segmentResults: Bundle) {
                if (generation != recognitionGeneration || !acceptingRecognitionResults) return
                onPartialResult(segmentResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty())
            }
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    fun speak(text: String, korean: Boolean, accent: VoiceAccent) {
        currentPromptId = null
        stopDevice()
        if (deviceSttWanted()) deviceStt.warmUp()
        cancelPendingChime()
        cancelPendingSpeak()
        cancelPendingListen()
        recognitionGeneration++
        recognitionStarting = false
        acceptingRecognitionResults = false
        recognizer?.cancel()
        closeOutdoorInput()
        restoreRecognitionAudio()
        val wasInCallMode = bluetoothRouteActive || communicationRouteActive
        restoreAudioRoute()
        val prompt = PendingPrompt(text, korean, accent)
        // After the app-owned microphone was closed the phone re-routes its audio; a warmer that kept running through that
        // can be stale and the first words get lost, so start it again and let it warm up before speaking.
        if (lastListenDevice) { outputWarmer.stop(); lastListenDevice = false }
        // Open the output path now so it is fully awake when the first word is spoken.
        outputWarmer.start()
        if (!ttsReady) {
            pendingPrompt = prompt
            return
        }
        waitForMediaRoute(prompt, wasInCallMode)
    }

    /**
     * Right after the microphone phase the headset is still in call (SCO) mode. Speaking
     * before it has switched back to media (A2DP) either loses the first words or the
     * whole sentence, so wait until the media route is really back (bounded). In every
     * case the output warmer must have held the path open for a moment first, otherwise
     * the speaker amplifier swallows the start of the sentence.
     */
    private fun waitForMediaRoute(prompt: PendingPrompt, wasInCallMode: Boolean) {
        val startedAt = SystemClock.elapsedRealtime()
        lateinit var check: Runnable
        check = Runnable {
            val waited = SystemClock.elapsedRealtime() - startedAt
            val routeReady = !wasInCallMode ||
                if (Build.VERSION.SDK_INT >= 33) waited >= 150L && mediaRouteReady() else waited >= 500L
            val warm = !outputWarmer.isRunning || outputWarmer.warmMillis() >= (if (onBluetoothOutput()) OUTPUT_WARM_BT_MILLIS else OUTPUT_WARM_MILLIS)
            if ((routeReady && warm) || waited >= 1500L) {
                pendingSpeak = null
                speakNow(prompt, 0)
            } else mainHandler.postDelayed(check, 50L)
        }
        pendingSpeak = check
        mainHandler.post(check)
    }

    /** True when sound for the media stream currently goes to a Bluetooth headset or speaker. */
    private fun onBluetoothOutput(): Boolean = runCatching {
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        audioManager?.getAudioDevicesForAttributes(attributes)?.any {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_BLE_SPEAKER || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        } ?: false
    }.getOrDefault(false)

    private fun communicationDeviceIsBluetooth(): Boolean = runCatching {
        val type = audioManager?.communicationDevice?.type
        type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || type == AudioDeviceInfo.TYPE_BLE_HEADSET
    }.getOrDefault(true)

    private fun mediaRouteReady(): Boolean = runCatching {
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val device = audioManager?.getAudioDevicesForAttributes(attributes)?.firstOrNull() ?: return@runCatching true
        device.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO && device.type != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
    }.getOrDefault(true)

    private fun cancelPendingSpeak() {
        pendingSpeak?.let(mainHandler::removeCallbacks)
        pendingSpeak = null
        promptWatchdog?.let(mainHandler::removeCallbacks)
        promptWatchdog = null
    }

    private fun speakNow(prompt: PendingPrompt, attempt: Int) {
        val locale = if (prompt.korean) Locale.KOREA else when (prompt.accent) {
            VoiceAccent.US -> Locale.US
            VoiceAccent.UK -> Locale.UK
        }
        // The natural on-device voice (English only) when it is installed; the system voice below is the spare.
        if (!prompt.korean && !neuralFailed && NeuralTts.ready(appContext)) {
            val nid = "prompt-${++promptVersion}"
            currentPromptId = nid
            promptStarted = false
            val spoke = NeuralTts.speak(appContext, naturalizeForSpeech(prompt.text, false),
                if (prompt.accent == VoiceAccent.UK) NeuralTts.SPEAKER_UK else NeuralTts.usSpeaker(appContext), 0.92f, nid, true,
                object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) = promptListener.onStart(utteranceId)
                    override fun onDone(utteranceId: String?) = promptListener.onDone(utteranceId)
                    @Deprecated("Required by platform listener")
                    override fun onError(utteranceId: String?) {
                        mainHandler.post { if (utteranceId == currentPromptId) { neuralFailed = true; speakNow(prompt, attempt) } }
                    }
                }, if (onBluetoothOutput()) 500 else 150)
            if (spoke) return
        }
        val key = locale.toLanguageTag()
        if (appliedVoiceKey != key) {
            val languageResult = tts.setLanguage(locale)
            if (languageResult == TextToSpeech.LANG_MISSING_DATA || languageResult == TextToSpeech.LANG_NOT_SUPPORTED) {
                onUnavailable(if (prompt.korean) "한국어 TTS 음성이 설치되어 있지 않습니다." else "영어 TTS 음성이 설치되어 있지 않습니다.")
                return
            }
            bestVoice(locale)?.let { runCatching { tts.voice = it } }
            appliedVoiceKey = key
        }
        tts.setSpeechRate(if (prompt.korean) .90f else .84f)
        tts.setPitch(1f)
        val params = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1f) }
        val id = "prompt-${++promptVersion}"
        currentPromptId = id
        promptStarted = false
        // The output warmer (started in speak) keeps the speaker / Bluetooth link awake, so the
        // sentence can start at once. A TTS silent utterance writes no audio and did not help.
        val result = tts.speak(naturalizeForSpeech(prompt.text, prompt.korean), TextToSpeech.QUEUE_FLUSH, params, id)
        if (result == TextToSpeech.ERROR) {
            onUnavailable("예문 음성을 재생하지 못했습니다. 미디어 음량을 확인해 주세요.")
            return
        }
        // If the engine never starts the utterance, retry once instead of leaving the lesson silent.
        val watchdog = Runnable {
            if (currentPromptId != id || promptStarted) return@Runnable
            tts.stop()
            if (attempt < 1) speakNow(prompt, attempt + 1)
            else {
                outputWarmer.stop()
                onNotice("예문 음성이 재생되지 않아 다음 단계로 넘어갑니다.")
                onPromptFinished()
            }
        }
        promptWatchdog = watchdog
        mainHandler.postDelayed(watchdog, 3000L)
    }

    /** Best installed voice for the locale: offline first, then quality, then low latency. */
    private fun bestVoice(locale: Locale): Voice? = tts.voices.orEmpty()
        .filter { it.locale.language == locale.language && it.locale.country == locale.country }
        .filter { TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features }
        .maxWithOrNull(compareBy<Voice> { if (it.isNetworkConnectionRequired) 0 else 1 }
            .thenBy { it.quality }.thenBy { -it.latency })

    private fun naturalizeForSpeech(text: String, korean: Boolean): String {
        val trimmed = text.trim()
        if (korean || trimmed.isEmpty() || trimmed.last() in ".?!") return trimmed
        val firstWord = trimmed.substringBefore(' ').lowercase(Locale.US).trim('"', '\'', '“', '‘')
        val questionStarters = setOf(
            "who", "what", "when", "where", "why", "how",
            "am", "is", "are", "was", "were", "do", "does", "did",
            "can", "could", "will", "would", "shall", "should", "have", "has", "had"
        )
        return trimmed + if (firstWord in questionStarters) "?" else "."
    }

    // ---- On-device (Whisper) recognition, the same engine as 롤플레잉; Google stays as the spare. ----
    private var deviceSttInstance: com.hdlee73.englishstudy.roleplay.OnDeviceStt? = null
    private val deviceStt: com.hdlee73.englishstudy.roleplay.OnDeviceStt
        get() = deviceSttInstance ?: com.hdlee73.englishstudy.roleplay.OnDeviceStt(appContext).also { deviceSttInstance = it }
    private var deviceActive = false
    private var deviceFailed = false
    private var deviceTick: Runnable? = null
    private var lastPeekAt = 0L
    private var peeking = false
    private var lastPeekSamples = 0
    /** The last listening session used the microphone directly (AudioRecord): the output path needs a fresh start afterwards. */
    private var lastListenDevice = false
    @Volatile private var deviceLimit = false
    /** Set by the screen: false for the strict level (Whisper tends to write a mispronounced word correctly, which would make strict scoring lenient). */
    var allowDeviceStt: Boolean = true

    private fun deviceSttWanted(): Boolean = allowDeviceStt && !deviceFailed &&
        appContext.getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean("rpDeviceStt", true) && deviceStt.modelReady()

    private fun stopDevice() {
        deviceActive = false
        deviceTick?.let(mainHandler::removeCallbacks)
        deviceTick = null
        peeking = false
        deviceSttInstance?.cancel()
    }

    private fun listenDevice(expectedText: String) {
        cancelPendingListen()
        cancelPendingChime()
        stopDevice()
        acceptingRecognitionResults = false
        recognitionStarting = false
        recognitionGeneration++
        recognizer?.destroy()
        recognizer = null
        closeOutdoorInput()
        restoreRecognitionAudio()
        val gen = recognitionGeneration
        val routeDelay = maxOf(selectInputDevice(), 150L)
        if (bluetoothRouteActive || communicationRouteActive) outputWarmer.stop() else outputWarmer.start()
        val requestedAt = SystemClock.elapsedRealtime()
        lateinit var startListening: Runnable
        startListening = Runnable {
            pendingListen = null
            if (gen != recognitionGeneration) return@Runnable
            // The fixed wait for the headset microphone is only a guess: start as soon as the phone reports the headset as the
            // active device, and wait a little longer (bounded) when it has not yet, so the start of the sentence is not lost.
            if (bluetoothRouteActive && Build.VERSION.SDK_INT >= 31 && !communicationDeviceIsBluetooth() &&
                SystemClock.elapsedRealtime() - requestedAt < routeDelay + 800L) {
                pendingListen = startListening
                mainHandler.postDelayed(startListening, 50L)
                return@Runnable
            }
            deviceLimit = false
            lastPeekSamples = 0
            lastListenDevice = true
            val btInput = if (bluetoothRouteActive) runCatching {
                val routed = if (Build.VERSION.SDK_INT >= 31) audioManager?.communicationDevice else null
                audioManager?.getDevices(AudioManager.GET_DEVICES_INPUTS)?.firstOrNull {
                    (routed == null || it.address == routed.address) &&
                        (it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
                }
            }.getOrNull() else null
            val started = deviceStt.start(onLimit = { deviceLimit = true }, tee = if (isRecording()) recordingTee else null, preferred = btInput)
            if (!started) {
                deviceFailed = true
                onNotice("기기 안 음성 인식을 시작하지 못해 구글 인식으로 바꿨어요.")
                listen(expectedText)
                return@Runnable
            }
            onInputDeviceChanged((btInput?.productName?.let { "$it 마이크" } ?: "휴대전화 마이크") + " · 기기 안 인식")
            deviceActive = true
            acceptingRecognitionResults = true
            lastPeekAt = SystemClock.elapsedRealtime()
            onRecognizerReady()
            val tick = object : Runnable {
                override fun run() {
                    if (gen != recognitionGeneration || !deviceActive) return
                    if (deviceLimit || deviceStt.endpoint(DEVICE_QUIET_MS)) { finishDevice(gen, expectedText); return }
                    val now = SystemClock.elapsedRealtime()
                    if (!peeking && deviceStt.heardSpeech() && now - lastPeekAt >= DEVICE_PEEK_MS &&
                        deviceStt.sampleCount() - lastPeekSamples >= DEVICE_PEEK_NEW_SAMPLES) {
                        peeking = true
                        lastPeekSamples = deviceStt.sampleCount()
                        deviceStt.peek(post = { mainHandler.post(it) }) { text ->
                            peeking = false
                            lastPeekAt = SystemClock.elapsedRealtime()
                            if (gen == recognitionGeneration && deviceActive && acceptingRecognitionResults && !text.isNullOrBlank()) onPartialResult(listOf(text))
                        }
                    }
                    mainHandler.postDelayed(this, 200L)
                }
            }
            deviceTick = tick
            mainHandler.postDelayed(tick, 200L)
        }
        pendingListen = startListening
        mainHandler.postDelayed(startListening, routeDelay)
    }

    private fun finishDevice(gen: Long, expectedText: String) {
        deviceActive = false
        deviceTick?.let(mainHandler::removeCallbacks)
        deviceTick = null
        peeking = false
        acceptingRecognitionResults = false
        deviceStt.finish(post = { mainHandler.post(it) }) { text ->
            if (gen != recognitionGeneration) return@finish
            if (text == null) {
                deviceFailed = true
                onNotice("기기 안 음성 인식이 실패해 구글 인식으로 바꿨어요.")
                listen(expectedText)
            } else {
                acceptingRecognitionResults = true
                onResult(if (text.isBlank()) emptyList() else listOf(text))
                acceptingRecognitionResults = false
            }
        }
    }

    fun listen(expectedText: String) {
        if (deviceSttWanted()) { listenDevice(expectedText); return }
        lastListenDevice = false
        stopDevice()
        if (!SpeechRecognizer.isRecognitionAvailable(appContext)) { onUnavailable("이 기기에서 음성 인식을 사용할 수 없습니다."); return }
        cancelPendingListen()
        cancelPendingChime()
        acceptingRecognitionResults = false
        recognitionStarting = false
        recognitionGeneration++
        recognizer?.destroy()
        closeOutdoorInput()
        val speechRecognizer = SpeechRecognizer.createSpeechRecognizer(appContext)
        recognizer = speechRecognizer
        speechRecognizer.setRecognitionListener(listener(recognitionGeneration))
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, recognitionLanguage)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, recognitionLanguage)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 8)
            val expectedWords = expectedText.trim().split(Regex("\\s+")).filter(String::isNotBlank)
            val minimumLength = (expectedWords.size * 300L).coerceIn(1_500L, 7_000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, minimumLength)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 3_000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1_800L)
            if (Build.VERSION.SDK_INT >= 33 && biasTowardExpected) {
                val normalizedWords = expectedWords.map { it.trim('.', ',', '!', '?', ';', ':', '"', '\'', '’') }
                    .filter { it.length >= 3 }
                val phrases = buildList {
                    add(expectedText)
                    addAll(normalizedWords)
                    addAll(normalizedWords.zipWithNext { first, second -> "$first $second" })
                }.distinct().take(24)
                putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, ArrayList(phrases))
            }
            if (Build.VERSION.SDK_INT >= 33) {
                putExtra(RecognizerIntent.EXTRA_ENABLE_FORMATTING, RecognizerIntent.FORMATTING_OPTIMIZE_QUALITY)
                putExtra(RecognizerIntent.EXTRA_HIDE_PARTIAL_TRAILING_PUNCTUATION, true)
            }
        }
        cancelPendingListen()
        silenceRecognitionAudio()
        acceptingRecognitionResults = false
        recognitionStarting = false
        speechRecognizer.cancel()
        // Give a cancelled/finished recognizer session time to release before a retry.
        // Late callbacks remain ignored until the new session reports ready.
        val routeDelay = maxOf(selectInputDevice(), 250L)
        // On the plain phone route the warmer keeps running under the (muted) recognition
        // so the result chime starts instantly. In call/SCO mode media is routed oddly, so stop it.
        if (bluetoothRouteActive || communicationRouteActive) outputWarmer.stop() else outputWarmer.start()
        pendingListen = Runnable {
            pendingListen = null
            acceptingRecognitionResults = false
            recognitionStarting = true
            val recordingWanted = isRecording()
            if (!recordingWanted) recordingNoticeShown = false
            if ((outdoorAudio || recordingWanted) && !injectionFailed && Build.VERSION.SDK_INT >= 33) {
                val source = OutdoorAudioSource(recordingTee, outdoor = outdoorAudio || bluetoothRouteActive)
                runCatching {
                    val routed = if (Build.VERSION.SDK_INT >= 31) audioManager?.communicationDevice else null
                    val inputs = audioManager?.getDevices(AudioManager.GET_DEVICES_INPUTS).orEmpty()
                    val device = if (bluetoothRouteActive) inputs.firstOrNull { it.address == routed?.address && it.type in setOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET) }
                        else inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
                    if (bluetoothRouteActive) check(device != null)
                    source.attach(intent, device)
                    outdoorSource = source
                    onInputDeviceChanged("${device?.productName ?: "휴대전화"} 마이크 · " + when {
                        !outdoorAudio -> "녹음 입력"
                        source.noiseSuppressed -> "야외 잡음 보정"
                        else -> "야외 입력"
                    })
                }.onFailure {
                    source.close()
                    injectionFailed = true
                    intent.removeExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE)
                }
            }
            if (recordingWanted && outdoorSource == null && !recordingNoticeShown) {
                recordingNoticeShown = true
                onNotice("이 기기의 음성 인식에서는 녹음을 사용할 수 없어 녹음 없이 진행합니다.")
            }
            runCatching { speechRecognizer.startListening(intent) }.onSuccess {
                pendingReadyTimeout = Runnable {
                    pendingReadyTimeout = null
                    if (recognitionStarting) {
                        recognitionStarting = false
                        if (outdoorSource != null) injectionFailed = true
                        closeOutdoorInput()
                        onResult(emptyList())
                    }
                }.also { mainHandler.postDelayed(it, 5_000L) }
            }.onFailure {
                acceptingRecognitionResults = false
                recognitionStarting = false
                restoreAudioRoute()
                onUnavailable("마이크를 시작하지 못했습니다. 오디오 권한과 블루투스 연결을 확인해 주세요.")
            }
        }.also { mainHandler.postDelayed(it, routeDelay) }
    }

    private fun selectInputDevice(): Long {
        if (bluetoothRouteActive && Build.VERSION.SDK_INT >= 31) {
            val current = audioManager?.communicationDevice
            val wanted = audioManager?.availableCommunicationDevices?.let { preferredBluetooth(it, current) }
            if (!usePhoneMic() && current != null && wanted != null && current.id == wanted.id) return 0L
            restoreAudioRoute()
        }
        if (usePhoneMic()) {
            restoreAudioRoute()
            selectPhoneInput()
            onInputDeviceChanged("휴대전화 마이크")
            return 250L
        }
        if (bluetoothRouteActive) return 0L
        onInputDeviceChanged("휴대전화 마이크")
        if (audioManager == null) return 0L
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return 0L
                val available = audioManager.availableCommunicationDevices
                val bluetooth = preferredBluetooth(available, null)
                    ?: run {
                        // Only pin the phone mic when some Bluetooth device (e.g. a watch) could take
                        // over the input. Otherwise stay in normal mode: call mode switches the mic to
                        // the voice-call path (narrower, heavily processed), which hurts recognition,
                        // and switching back afterwards clipped the start of the next sentence.
                        val anyBluetooth = available.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
                        if (!anyBluetooth) return 0L
                        selectPhoneInput(); return 250L
                    }
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                if (audioManager.setCommunicationDevice(bluetooth)) {
                    bluetoothRouteActive = true
                    communicationRouteActive = true
                    onInputDeviceChanged("${bluetooth.productName} 마이크")
                    800L
                } else {
                    audioManager.mode = AudioManager.MODE_NORMAL
                    0L
                }
            } else {
                val bluetooth = preferredBluetooth(audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).toList(), null)
                    ?: return 0L
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                @Suppress("DEPRECATION")
                audioManager.startBluetoothSco()
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = true
                bluetoothRouteActive = true
                onInputDeviceChanged("${bluetooth.productName} 마이크")
                    1_000L
            }
        }.getOrElse {
            bluetoothRouteActive = false
            audioManager.mode = AudioManager.MODE_NORMAL
            0L
        }
    }

    /** The phone microphone is used only when asked for and no headset is there to override it. */
    private fun usePhoneMic(): Boolean {
        if (!phoneMic) return false
        if (!headsetMicAlways || audioManager == null) return true
        val permitted = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        if (!permitted) return true
        val devices = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) audioManager.availableCommunicationDevices
            else audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).toList()
        }.getOrDefault(emptyList())
        return preferredBluetooth(devices, null) == null
    }

    private fun selectPhoneInput() {
        if (audioManager == null || Build.VERSION.SDK_INT < 31) return
        runCatching {
            val phone = audioManager.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
                ?: audioManager.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            if (phone != null) {
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                communicationRouteActive = audioManager.setCommunicationDevice(phone)
                if (!communicationRouteActive) audioManager.mode = AudioManager.MODE_NORMAL
            }
        }
    }

    /**
     * Which Bluetooth headset to record from. Order: the one picked in settings, the one
     * the media sound is currently playing through (so a second paired device such as a
     * car kit or speaker is not grabbed), the one already in use, then BLE over SCO.
     */
    private fun preferredBluetooth(devices: List<AudioDeviceInfo>, current: AudioDeviceInfo?): AudioDeviceInfo? {
        val headsets = devices.filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
        if (bluetoothInputAddress.isNotBlank()) headsets.firstOrNull { it.address == bluetoothInputAddress }?.let { return it }
        val usable = headsets.filter { !isWatchDevice(it) }
        val playing = activeMediaOutputAddress()
        if (!playing.isNullOrBlank()) usable.firstOrNull { it.address == playing }?.let { return it }
        if (current != null) usable.firstOrNull { it.id == current.id }?.let { return it }
        return usable.maxByOrNull { if (it.type == AudioDeviceInfo.TYPE_BLE_HEADSET) 2 else 1 }
    }

    private fun activeMediaOutputAddress(): String? {
        if (Build.VERSION.SDK_INT < 33) return null
        return runCatching {
            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            audioManager?.getAudioDevicesForAttributes(attributes)
                ?.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                }?.address
        }.getOrNull()
    }

    fun refreshBluetoothDevices() {
        val audio = audioManager ?: return
        val permitted = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        val choices = if (!permitted) emptyList() else runCatching {
            val all = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) audio.availableCommunicationDevices
                else audio.getDevices(AudioManager.GET_DEVICES_INPUTS).toList()
            all.filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
                .filter { it.address.isNotBlank() }
                .distinctBy { it.address }
                .map { BluetoothChoice(it.address, it.productName.toString(), isWatchDevice(it)) }
        }.getOrDefault(emptyList())
        mainHandler.post { onBluetoothDevicesChanged(choices) }
    }

    private fun isWatchDevice(device: AudioDeviceInfo): Boolean {
        val pairedClass = runCatching {
            appContext.getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices
                ?.firstOrNull { it.address == device.address }?.bluetoothClass?.deviceClass
        }.getOrNull()
        return BluetoothInputPolicy.isWatch(device.productName.toString(), pairedClass)
    }

    private fun closeOutdoorInput() { outdoorSource?.close(); outdoorSource = null }

    private fun restoreAudioRoute() {
        if (audioManager == null || (!bluetoothRouteActive && !communicationRouteActive)) return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                audioManager.stopBluetoothSco()
                @Suppress("DEPRECATION")
                run { audioManager.isBluetoothScoOn = false }
            }
            audioManager.mode = AudioManager.MODE_NORMAL
        }
        bluetoothRouteActive = false
        communicationRouteActive = false
    }

    private fun cancelPendingListen() {
        pendingListen?.let(mainHandler::removeCallbacks)
        pendingListen = null
        pendingReadyTimeout?.let(mainHandler::removeCallbacks)
        pendingReadyTimeout = null
    }

    private fun silenceRecognitionAudio() {
        if (audioManager == null) return
        listOf(
            AudioManager.STREAM_MUSIC,
            AudioManager.STREAM_SYSTEM,
            AudioManager.STREAM_NOTIFICATION,
            AudioManager.STREAM_VOICE_CALL
        ).forEach { stream ->
            if (stream !in streamsMutedForRecognition && !audioManager.isStreamMute(stream)) {
                runCatching {
                    audioManager.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, 0)
                    streamsMutedForRecognition += stream
                }
            }
        }
    }

    private fun restoreRecognitionAudio() {
        if (audioManager == null) return
        streamsMutedForRecognition.toList().forEach { stream ->
            runCatching { audioManager.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, 0) }
        }
        streamsMutedForRecognition.clear()
    }

    fun playSuccessSound(onFinished: () -> Unit) {
        val fresh = lastListenDevice
        val wasInCallMode = bluetoothRouteActive || communicationRouteActive
        stopActivity()
        if (fresh) { outputWarmer.stop(); lastListenDevice = false }
        // After a headset-microphone phase the phone is still switching the headset back to normal (media) playback, which can
        // take a second: a chime played now is lost or smeared. So wait for the media route (bounded) and for a longer warm-up
        // on Bluetooth, like the spoken sentence does.
        val bluetooth = wasInCallMode || onBluetoothOutput()
        val needWarm = if (bluetooth) CHIME_WARM_BT_MILLIS else CHIME_WARM_MILLIS
        outputWarmer.start()
        val token = ++chimeToken
        val startedAt = SystemClock.elapsedRealtime()
        lateinit var play: Runnable
        play = Runnable {
            val waited = SystemClock.elapsedRealtime() - startedAt
            val routeReady = !wasInCallMode ||
                if (Build.VERSION.SDK_INT >= 33) waited >= 150L && mediaRouteReady() else waited >= 500L
            val warm = outputWarmer.warmMillis() >= needWarm
            if (!((routeReady && warm) || waited >= 1500L)) { mainHandler.postDelayed(play, 50L); return@Runnable }
            pendingChime = null
            startSuccessSound {
                // A new prompt may already have taken over the warmer; leave it running then.
                if (token == chimeToken) outputWarmer.stop()
                onFinished()
            }
        }
        pendingChime = play
        mainHandler.postDelayed(play, 50L)
    }

    private fun startSuccessSound(onFinished: () -> Unit) {
        val soundId = successSoundId
        if (soundId != 0 && soundPool.play(soundId, 1f, 1f, 1, 0, 1f) != 0) {
            mainHandler.postDelayed(onFinished, successSoundMillis)
            return
        }
        runCatching {
            val player = MediaPlayer.create(appContext, R.raw.result_success, chimeAttributes, 0)
                ?: error("결과음을 준비하지 못했습니다.")
            var finished = false
            fun finish() {
                if (finished) return
                finished = true
                player.release()
                onFinished()
            }
            player.setVolume(1f, 1f)
            player.setOnCompletionListener { finish() }
            player.setOnErrorListener { _, _, _ -> finish(); true }
            player.start()
        }.onFailure { mainHandler.post(onFinished) }
    }

    private fun cancelPendingChime() {
        chimeToken++
        pendingChime?.let(mainHandler::removeCallbacks)
        pendingChime = null
    }

    fun stop() { stopActivity(); cancelPendingChime(); outputWarmer.stop() }

    private fun stopActivity() { stopDevice(); recognitionGeneration++; closeOutdoorInput(); currentPromptId = null; pendingPrompt = null; cancelPendingSpeak(); cancelPendingListen(); acceptingRecognitionResults = false; recognitionStarting = false; recognizer?.cancel(); restoreRecognitionAudio(); restoreAudioRoute(); NeuralTts.stop(); tts.stop() }
    fun destroy() { stopDevice(); deviceSttInstance?.release(); cancelPendingChime(); outputWarmer.stop(); soundPool.release(); recognitionGeneration++; closeOutdoorInput(); currentPromptId = null; pendingPrompt = null; cancelPendingSpeak(); cancelPendingListen(); acceptingRecognitionResults = false; recognitionStarting = false; recognizer?.destroy(); restoreRecognitionAudio(); restoreAudioRoute(); NeuralTts.stop(); tts.shutdown() }

    private companion object {
        const val DEVICE_QUIET_MS = 800
        const val DEVICE_PEEK_MS = 300L
        const val DEVICE_PEEK_NEW_SAMPLES = 16_000 * 3 / 10
        const val OUTPUT_WARM_MILLIS = 350L
        const val OUTPUT_WARM_BT_MILLIS = 600L
        const val CHIME_WARM_BT_MILLIS = 500L
        const val CHIME_WARM_MILLIS = 150L

        /** Length of a 16-bit PCM WAV resource, read from its header. */
        fun rawWavMillis(context: Context, resId: Int): Long? = runCatching {
            context.resources.openRawResource(resId).use { input ->
                val header = ByteArray(4096)
                val read = input.read(header)
                fun int(at: Int) = (header[at].toInt() and 0xff) or ((header[at + 1].toInt() and 0xff) shl 8) or
                    ((header[at + 2].toInt() and 0xff) shl 16) or ((header[at + 3].toInt() and 0xff) shl 24)
                var at = 12
                var byteRate = 0
                while (at + 8 <= read) {
                    val id = String(header, at, 4, Charsets.US_ASCII)
                    val size = int(at + 4)
                    if (id == "fmt ") byteRate = int(at + 16)
                    if (id == "data") return@use if (byteRate > 0) size * 1000L / byteRate else null
                    at += 8 + size + (size and 1)
                }
                null
            }
        }.getOrNull()
    }
}
