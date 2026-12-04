// Adapted from flutter_tts 4.2.5, Copyright (c) 2018 Daniel Lutton.
// MIT licensed; see third_party/flutter_tts/LICENSE.

package com.muxable.ondevicetts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import io.flutter.Log
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.MethodChannel.MethodCallHandler
import io.flutter.plugin.common.MethodChannel.Result
import java.io.File
import java.lang.reflect.Field
import java.util.Locale
import java.util.MissingResourceException
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException


/** SystemTtsPlugin  */
class SystemTtsPlugin : MethodCallHandler, FlutterPlugin {
    private var handler: Handler? = null
    private var methodChannel: MethodChannel? = null
    private var speakResult: Result? = null
    private var synthResult: Result? = null
    private var awaitSpeakCompletion = false
    private var speaking = false
    private var awaitSynthCompletion = false
    // The synthesis the pending synthResult waits for, so a late callback
    // from one that was stopped or superseded can't complete another.
    private var synthUtterance: String? = null
    private var context: Context? = null
    private var tts: TextToSpeech? = null
    private val tag = "TTS"
    private val pendingMethodCalls = ArrayList<Runnable>()
    private val utterances = HashMap<String, String>()
    private var bundle: Bundle? = null
    private var silencems = 0
    private var lastProgress = 0
    private var currentText: String? = null
    private var pauseText: String? = null
    private var isPaused: Boolean = false
    private var queueMode: Int = TextToSpeech.QUEUE_FLUSH
    private var ttsStatus: Int? = null
    private var selectedEngine: String? = null
    private var engineResult: Result? = null
    private var audioManager: AudioManager? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var filePlayer: MediaPlayer? = null
    private var playResult: Result? = null
    // Single-threaded executors keep blocking TextToSpeech and MediaPlayer
    // Binder IPC off the main thread while preserving call ordering.
    private var ttsExecutor: ExecutorService? = null
    private var mediaExecutor: ExecutorService? = null
    private val preparationStalled = Runnable {
        finishPlayback(null, "MediaPlayer didn't prepare the file")
    }
    private val playbackStalled = Runnable {
        // The output stopped consuming audio; don't hang the caller.
        Log.w(tag, "File playback stalled")
        finishPlayback(1)
    }

    companion object {
        private const val SILENCE_PREFIX = "SIL_"
        private const val SYNTHESIZE_TO_FILE_PREFIX = "STF_"
        private const val STALL_TIMEOUT_MS = 5000L
        private const val PREPARE_TIMEOUT_MS = 10000L
        private const val UNKNOWN_DURATION_MS = 30000L
    }

    private fun initInstance(messenger: BinaryMessenger, context: Context) {
        this.context = context
        methodChannel = MethodChannel(messenger, "on_device_tts/system")
        methodChannel!!.setMethodCallHandler(this)
        handler = Handler(Looper.getMainLooper())
        bundle = Bundle()
        ttsExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "on_device_tts-system")
        }
        mediaExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "on_device_tts-media")
        }
        tts = TextToSpeech(context, onInitListenerWithoutCallback)
    }

    /** Android Plugin APIs  */
    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        initInstance(binding.binaryMessenger, binding.applicationContext)
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        stop()
        val engine = tts
        tts = null
        if (engine != null) {
            runOnExecutor(ttsExecutor) {
                try {
                    engine.shutdown()
                } catch (e: Exception) {
                    Log.d(tag, "shutdown: " + e.message)
                }
            }
        }
        ttsExecutor?.shutdown()
        ttsExecutor = null
        mediaExecutor?.shutdown()
        mediaExecutor = null
        context = null
        methodChannel!!.setMethodCallHandler(null)
        methodChannel = null
    }

    private fun runOnExecutor(executor: ExecutorService?, task: () -> Unit): Boolean {
        if (executor == null || executor.isShutdown) return false
        return try {
            executor.execute(task)
            true
        } catch (_: RejectedExecutionException) {
            false
        }
    }

    private fun runTtsTask(result: Result? = null, task: (TextToSpeech) -> Unit) {
        val engine = tts
        if (engine == null) {
            result?.success(null)
            return
        }
        val scheduled = runOnExecutor(ttsExecutor) {
            task(engine)
        }
        if (!scheduled) {
            result?.success(null)
        }
    }

    private fun postSuccess(result: Result, value: Any?) {
        handler?.post { result.success(value) }
    }

    private val utteranceProgressListener: UtteranceProgressListener =
        object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String) {
                if (utteranceId.startsWith(SYNTHESIZE_TO_FILE_PREFIX)) {
                    invokeMethod("synth.onStart", true)
                } else {
                    if (isPaused) {
                        invokeMethod("speak.onContinue", true)
                        isPaused = false
                    } else {
                        Log.d(tag, "Utterance ID has started: $utteranceId")
                        invokeMethod("speak.onStart", true)
                    }
                }
                if (Build.VERSION.SDK_INT < 26) {
                    onProgress(utteranceId, 0, utterances[utteranceId]!!.length)
                }
            }

            override fun onDone(utteranceId: String) {
                if (utteranceId.startsWith(SILENCE_PREFIX)) return
                if (utteranceId.startsWith(SYNTHESIZE_TO_FILE_PREFIX)) {
                    Log.d(tag, "Utterance ID has completed: $utteranceId")
                    synthCompletion(utteranceId, 1)
                    invokeMethod("synth.onComplete", true)
                } else {
                    Log.d(tag, "Utterance ID has completed: $utteranceId")
                    if (awaitSpeakCompletion && queueMode == TextToSpeech.QUEUE_FLUSH) {
                        speakCompletion(1)
                    }
                    invokeMethod("speak.onComplete", true)
                }
                lastProgress = 0
                pauseText = null
                utterances.remove(utteranceId)
                releaseAudioFocus()
            }

            override fun onStop(utteranceId: String, interrupted: Boolean) {
                Log.d(
                    tag,
                    "Utterance ID has been stopped: $utteranceId. Interrupted: $interrupted"
                )
                if (awaitSpeakCompletion) {
                    speaking = false
                }
                if (isPaused) {
                    invokeMethod("speak.onPause", true)
                } else {
                    invokeMethod("speak.onCancel", true)
                }
                releaseAudioFocus()
            }

            private fun onProgress(utteranceId: String?, startAt: Int, endAt: Int) {
                if (utteranceId != null && !utteranceId.startsWith(SYNTHESIZE_TO_FILE_PREFIX)) {
                    val text = utterances[utteranceId]
                    val data = HashMap<String, String?>()
                    data["text"] = text
                    data["start"] = startAt.toString()
                    data["end"] = endAt.toString()
                    data["word"] = text!!.substring(startAt, endAt)
                    invokeMethod("speak.onProgress", data)
                }
            }

            // Requires Android 26 or later
            override fun onRangeStart(utteranceId: String, startAt: Int, endAt: Int, frame: Int) {
                if (!utteranceId.startsWith(SYNTHESIZE_TO_FILE_PREFIX)) {
                    lastProgress = startAt
                    super.onRangeStart(utteranceId, startAt, endAt, frame)
                    onProgress(utteranceId, startAt, endAt)
                }
            }

            @Deprecated("")
            override fun onError(utteranceId: String) {
                if (utteranceId.startsWith(SYNTHESIZE_TO_FILE_PREFIX)) {
                    synthCompletion(utteranceId, null, "Error from TextToSpeech (synth)")
                    invokeMethod("synth.onError", "Error from TextToSpeech (synth)")
                } else {
                    if (awaitSpeakCompletion) {
                        speaking = false
                    }
                    invokeMethod("speak.onError", "Error from TextToSpeech (speak)")
                }
                releaseAudioFocus()
            }

            override fun onError(utteranceId: String, errorCode: Int) {
                if (utteranceId.startsWith(SYNTHESIZE_TO_FILE_PREFIX)) {
                    synthCompletion(
                        utteranceId, null, "Error from TextToSpeech (synth) - $errorCode",
                    )
                    invokeMethod("synth.onError", "Error from TextToSpeech (synth) - $errorCode")
                } else {
                    if (awaitSpeakCompletion) {
                        speaking = false
                    }
                    invokeMethod("speak.onError", "Error from TextToSpeech (speak) - $errorCode")
                }
            }
        }

    fun speakCompletion(success: Int) {
        speaking = false
        handler!!.post {
            speakResult?.success(success)
            speakResult = null
        }
    }

    /**
     * Completes the pending synthesis call with [success], or with [error]
     * when [success] is null, if [utteranceId] is the synthesis it waits for.
     * Callbacks arrive on a binder thread; the state is only touched on the
     * main thread.
     */
    private fun synthCompletion(utteranceId: String, success: Int?, error: String? = null) {
        handler!!.post {
            if (utteranceId != synthUtterance) return@post
            val result = synthResult
            synthResult = null
            synthUtterance = null
            if (success != null) {
                result?.success(success)
            } else {
                result?.error("SynthesisError", error, null)
            }
        }
    }

    private fun handleTtsInit(status: Int, callbackResult: Result?) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.setOnUtteranceProgressListener(utteranceProgressListener)
            runTtsTask { engine ->
                try {
                    val locale: Locale = engine.defaultVoice.locale
                    if (isLanguageAvailable(engine, locale)) {
                        engine.language = locale
                    }
                } catch (e: NullPointerException) {
                    Log.e(tag, "getDefaultLocale: " + e.message)
                } catch (e: IllegalArgumentException) {
                    Log.e(tag, "getDefaultLocale: " + e.message)
                }
            }
            if (callbackResult != null) {
                postSuccess(callbackResult, 1)
            }
        } else {
            if (callbackResult != null) {
                handler?.post {
                    callbackResult.error(
                        "TtsError",
                        "Failed to initialize TextToSpeech with status: $status",
                        null,
                    )
                }
            } else {
                Log.e(tag, "Failed to initialize TextToSpeech with status: $status")
            }
        }

        // Drain pending calls outside the lock and on the main thread so Binder
        // IPC and Flutter channel replies never block or deadlock.
        val pending: List<Runnable>
        synchronized(this@SystemTtsPlugin) {
            ttsStatus = status
            pending = ArrayList(pendingMethodCalls)
            pendingMethodCalls.clear()
        }
        if (pending.isNotEmpty()) {
            handler?.post {
                for (call in pending) {
                    call.run()
                }
            }
        }
    }

    private val onInitListenerWithCallback: TextToSpeech.OnInitListener =
        TextToSpeech.OnInitListener { status ->
            handleTtsInit(status, engineResult)
        }

    private val onInitListenerWithoutCallback: TextToSpeech.OnInitListener =
        TextToSpeech.OnInitListener { status ->
            handleTtsInit(status, null)
        }

    override fun onMethodCall(call: MethodCall, result: Result) {
        // If TTS is still loading
        synchronized(this@SystemTtsPlugin) {
            if (ttsStatus == null) {
                // Suspend method call until the TTS engine is ready
                val suspendedCall = Runnable { onMethodCall(call, result) }
                pendingMethodCalls.add(suspendedCall)
                return
            }
        }
        when (call.method) {
            "speak" -> {
                var text: String = call.argument("text")!!
                val focus: Boolean = call.argument("focus")!!
                if (pauseText == null) {
                    pauseText = text
                    currentText = pauseText!!
                }
                if (isPaused) {
                    // Ensure the text hasn't changed
                    if (currentText == text) {
                        text = pauseText!!
                    } else {
                        pauseText = text
                        currentText = pauseText!!
                        lastProgress = 0
                    }
                }
                if (speaking) {
                    // If TTS is set to queue mode, allow the utterance to be queued up rather than discarded
                    if (queueMode == TextToSpeech.QUEUE_FLUSH) {
                        result.success(0)
                        return
                    }
                }
                val b = speak(text, focus)
                if (!b) {
                    synchronized(this@SystemTtsPlugin) {
                        val suspendedCall = Runnable { onMethodCall(call, result) }
                        pendingMethodCalls.add(suspendedCall)
                    }
                    return
                }
                // Only use await speak completion if queueMode is set to QUEUE_FLUSH
                if (awaitSpeakCompletion && queueMode == TextToSpeech.QUEUE_FLUSH) {
                    speaking = true
                    speakResult = result
                } else {
                    result.success(1)
                }
            }

            "awaitSpeakCompletion" -> {
                awaitSpeakCompletion = java.lang.Boolean.parseBoolean(call.arguments.toString())
                result.success(1)
            }

            "awaitSynthCompletion" -> {
                awaitSynthCompletion = java.lang.Boolean.parseBoolean(call.arguments.toString())
                result.success(1)
            }

            "getMaxSpeechInputLength" -> {
                val res = maxSpeechInputLength
                result.success(res)
            }

            "synthesizeToFile" -> {
                val text: String? = call.argument("text")
                val fileName: String? = call.argument("fileName")
                // A synthesis still pending was given up on; this one replaces it.
                synthResult?.success(0)
                val utteranceId = SYNTHESIZE_TO_FILE_PREFIX + UUID.randomUUID().toString()
                synthUtterance = utteranceId
                synthResult = if (awaitSynthCompletion) result else null
                if (!awaitSynthCompletion) result.success(1)
                // The engine always passes a full path in the app's storage.
                val params = Bundle(bundle)
                runTtsTask { engine ->
                    if (!synthesizeToFile(engine, text!!, fileName!!, utteranceId, params)) {
                        synthCompletion(utteranceId, null, "Failed to start synthesizing to file")
                    }
                }
            }

            "playFile" -> {
                val path: String = call.argument("path")!!
                playFile(path, result)
            }

            "pause" -> {
                isPaused = true
                if (pauseText != null) {
                    pauseText = pauseText!!.substring(lastProgress)
                }
                stop()
                result.success(1)
                if (speakResult != null) {
                    speakResult!!.success(0)
                    speakResult = null
                }
            }

            "stop" -> {
                isPaused = false
                pauseText = null
                stop()
                lastProgress = 0
                result.success(1)
                if (speakResult != null) {
                    speakResult!!.success(0)
                    speakResult = null
                }
            }

            "setEngine" -> {
                val engine: String = call.arguments.toString()
                setEngine(engine, result)
            }

            "setSpeechRate" -> {
                val rate: String = call.arguments.toString()
                // To make the FlutterTts API consistent across platforms,
                // Android 1.0 is mapped to flutter 0.5.
                setSpeechRate(rate.toFloat() * 2.0f, result)
            }

            "setVolume" -> {
                val volume: String = call.arguments.toString()
                setVolume(volume.toFloat(), result)
            }

            "setPitch" -> {
                val pitch: String = call.arguments.toString()
                setPitch(pitch.toFloat(), result)
            }

            "setLanguage" -> {
                val language: String = call.arguments.toString()
                setLanguage(language, result)
            }

            "getLanguages" -> getLanguages(result)
            "getVoices" -> getVoices(result)
            "getSpeechRateValidRange" -> getSpeechRateValidRange(result)
            "getEngines" -> getEngines(result)
            "getDefaultEngine" -> getDefaultEngine(result)
            "getDefaultVoice" -> getDefaultVoice(result)
            "setVoice" -> {
                val voice: HashMap<String?, String>? = call.arguments()
                setVoice(voice!!, result)
            }

            "clearVoice" -> clearVoice(result)

            "isLanguageAvailable" -> {
                val language: String = call.arguments.toString()
                val locale: Locale = Locale.forLanguageTag(language)
                runTtsTask(result) { engine ->
                    postSuccess(result, isLanguageAvailable(engine, locale))
                }
            }

            "setSilence" -> {
                val silencems: String = call.arguments.toString()
                this.silencems = silencems.toInt()
            }

            "setSharedInstance" -> result.success(1)
            "isLanguageInstalled" -> {
                val language: String = call.arguments.toString()
                runTtsTask(result) { engine ->
                    postSuccess(result, isLanguageInstalled(engine, language))
                }
            }

            "areLanguagesInstalled" -> {
                val languages: List<String?>? = call.arguments()
                runTtsTask(result) { engine ->
                    postSuccess(result, areLanguagesInstalled(engine, languages!!))
                }
            }

            "setQueueMode" -> {
                val queueMode: String = call.arguments.toString()
                this.queueMode = queueMode.toInt()
                result.success(1)
            }

            "setAudioAttributesForNavigation" -> {
                setAudioAttributesForNavigation()
                result.success(1)
            }

            else -> result.notImplemented()
        }
    }

    private fun setSpeechRate(rate: Float, result: Result) {
        runTtsTask(result) { engine ->
            engine.setSpeechRate(rate)
            postSuccess(result, 1)
        }
    }

    private fun isLanguageAvailable(engine: TextToSpeech, locale: Locale?): Boolean {
        return engine.isLanguageAvailable(locale) >= TextToSpeech.LANG_AVAILABLE
    }

    private fun areLanguagesInstalled(
        engine: TextToSpeech,
        languages: List<String?>,
    ): Map<String?, Boolean> {
        val result: MutableMap<String?, Boolean> = HashMap()
        for (language in languages) {
            result[language] = isLanguageInstalled(engine, language)
        }
        return result
    }

    private fun isLanguageInstalled(engine: TextToSpeech, language: String?): Boolean {
        val locale: Locale = Locale.forLanguageTag(language!!)
        if (isLanguageAvailable(engine, locale)) {
            var voiceToCheck: Voice? = null
            for (v in engine.voices.orEmpty()) {
                if (v.locale == locale && !v.isNetworkConnectionRequired) {
                    voiceToCheck = v
                    break
                }
            }
            if (voiceToCheck != null) {
                val features: Set<String> = voiceToCheck.features
                return (!features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED))
            }
        }
        return false
    }

    private fun setEngine(engine: String?, result: Result) {
        ttsStatus = null
        selectedEngine = engine
        engineResult = result
        tts = TextToSpeech(context, onInitListenerWithCallback, engine)
    }

    private fun setLanguage(language: String?, result: Result) {
        val locale: Locale = Locale.forLanguageTag(language!!)
        runTtsTask(result) { engine ->
            if (isLanguageAvailable(engine, locale)) {
                engine.language = locale
                postSuccess(result, 1)
            } else {
                postSuccess(result, 0)
            }
        }
    }

    private fun setVoice(voice: HashMap<String?, String>, result: Result) {
        val voiceCopy = HashMap(voice)
        runTtsTask(result) { engine ->
            try {
                for (ttsVoice in engine.voices.orEmpty()) {
                    if (ttsVoice.name == voiceCopy["name"] && ttsVoice.locale
                            .toLanguageTag() == voiceCopy["locale"]
                    ) {
                        engine.voice = ttsVoice
                        postSuccess(result, 1)
                        return@runTtsTask
                    }
                }
            } catch (e: Exception) {
                Log.d(tag, "setVoice: " + e.message)
            }
            Log.d(tag, "Voice name not found: $voiceCopy")
            postSuccess(result, 0)
        }
    }

    private fun clearVoice(result: Result) {
        runTtsTask(result) { engine ->
            try {
                engine.defaultVoice?.let { engine.voice = it }
            } catch (e: Exception) {
                Log.d(tag, "clearVoice: " + e.message)
            }
            postSuccess(result, 1)
        }
    }

    private fun setVolume(volume: Float, result: Result) {
        if (volume in (0.0f..1.0f)) {
            bundle!!.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume)
            result.success(1)
        } else {
            Log.d(tag, "Invalid volume $volume value - Range is from 0.0 to 1.0")
            result.success(0)
        }
    }

    private fun setPitch(pitch: Float, result: Result) {
        if (pitch in (0.5f..2.0f)) {
            runTtsTask(result) { engine ->
                engine.setPitch(pitch)
                postSuccess(result, 1)
            }
        } else {
            Log.d(tag, "Invalid pitch $pitch value - Range is from 0.5 to 2.0")
            result.success(0)
        }
    }

    private fun getVoices(result: Result) {
        runTtsTask(result) { engine ->
            val voices = ArrayList<HashMap<String, String>>()
            try {
                for (voice in engine.voices) {
                    val voiceMap = HashMap<String, String>()
                    readVoiceProperties(voiceMap, voice)
                    voices.add(voiceMap)
                }
                postSuccess(result, voices)
            } catch (e: NullPointerException) {
                Log.d(tag, "getVoices: " + e.message)
                postSuccess(result, null)
            }
        }
    }

    private fun getLanguages(result: Result) {
        runTtsTask(result) { engine ->
            val locales = ArrayList<String>()
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    // While this method was introduced in API level 21, it seems that it
                    // has not been implemented in the speech service side until API Level 23.
                    for (locale in engine.availableLanguages) {
                        locales.add(locale.toLanguageTag())
                    }
                } else {
                    for (locale in Locale.getAvailableLocales()) {
                        if (locale.variant.isEmpty() && isLanguageAvailable(engine, locale)) {
                            locales.add(locale.toLanguageTag())
                        }
                    }
                }
            } catch (e: MissingResourceException) {
                Log.d(tag, "getLanguages: " + e.message)
            } catch (e: NullPointerException) {
                Log.d(tag, "getLanguages: " + e.message)
            }
            postSuccess(result, locales)
        }
    }

    private fun getEngines(result: Result) {
        runTtsTask(result) { engine ->
            val engines = ArrayList<String>()
            try {
                for (engineInfo in engine.engines) {
                    engines.add(engineInfo.name)
                }
            } catch (e: Exception) {
                Log.d(tag, "getEngines: " + e.message)
            }
            postSuccess(result, engines)
        }
    }

    private fun getDefaultEngine(result: Result) {
        runTtsTask(result) { engine ->
            val defaultEngine: String? = engine.defaultEngine
            postSuccess(result, defaultEngine)
        }
    }

    private fun getDefaultVoice(result: Result) {
        runTtsTask(result) { engine ->
            val defaultVoice: Voice? = engine.defaultVoice
            val voice = HashMap<String, String>()
            if (defaultVoice != null) {
                readVoiceProperties(voice, defaultVoice)
            }
            postSuccess(result, voice)
        }
    }
    // Add voice properties into the voice map
    fun readVoiceProperties(map: MutableMap<String, String>, voice: Voice) {
        map["name"] = voice.name
        map["locale"] = voice.locale.toLanguageTag()
        map["quality"] = qualityToString(voice.quality)
        map["latency"] = latencyToString(voice.latency)
        map["network_required"] = if (voice.isNetworkConnectionRequired) "1" else "0"
        map["features"] = voice.features.joinToString(separator = "\t")

    }

    // Function to map quality integer to the constant name
    fun qualityToString(quality: Int): String {
        return when (quality) {
            Voice.QUALITY_VERY_HIGH -> "very high"
            Voice.QUALITY_HIGH -> "high"
            Voice.QUALITY_NORMAL -> "normal"
            Voice.QUALITY_LOW -> "low"
            Voice.QUALITY_VERY_LOW -> "very low"
            else -> "unknown"
        }
    }
    // Function to map latency integer to the constant name
    fun latencyToString(quality: Int): String {
        return when (quality) {
            Voice.LATENCY_VERY_HIGH -> "very high"
            Voice.LATENCY_HIGH -> "high"
            Voice.LATENCY_NORMAL -> "normal"
            Voice.LATENCY_LOW -> "low"
            Voice.LATENCY_VERY_LOW -> "very low"
            else -> "unknown"
        }
    }

    private fun getSpeechRateValidRange(result: Result) {
        // Valid values available in the android documentation.
        // https://developer.android.com/reference/android/speech/tts/TextToSpeech#setSpeechRate(float)
        // To make the FlutterTts API consistent across platforms,
        // we map Android 1.0 to flutter 0.5 and so on.
        val data = HashMap<String, String>()
        data["min"] = "0"
        data["normal"] = "0.5"
        data["max"] = "1.5"
        data["platform"] = "android"
        result.success(data)
    }

    private fun speak(text: String, focus: Boolean): Boolean {
        val uuid: String = UUID.randomUUID().toString()
        utterances[uuid] = text
        return if (ismServiceConnectionUsable(tts)) {
            if(focus){
                requestAudioFocus()
            }

            if (silencems > 0) {
                tts!!.playSilentUtterance(
                    silencems.toLong(),
                    TextToSpeech.QUEUE_FLUSH,
                    SILENCE_PREFIX + uuid
                )
                tts!!.speak(text, TextToSpeech.QUEUE_ADD, bundle, uuid) == 0
            } else {
                tts!!.speak(text, queueMode, bundle, uuid) == 0
            }
        } else {
            ttsStatus = null
            tts = TextToSpeech(context, onInitListenerWithoutCallback, selectedEngine)
            false
        }
    }

    private fun stop() {
        synthResult?.success(0)
        synthResult = null
        synthUtterance = null
        if (awaitSpeakCompletion) speaking = false
        runTtsTask { engine ->
            engine.stop()
        }
        finishPlayback(0)
    }

    /**
     * Plays a synthesized file in this process, so the app's foreground
     * service covers it in the background. Like [PcmPlayer], it plays as
     * media without requesting audio focus: it mixes with other audio, and
     * other audio can't pause it. Completes with 1 when playback ends, or 0
     * when [stop] cuts it off.
     */
    private fun playFile(path: String, result: Result) {
        finishPlayback(0)
        val player = MediaPlayer()
        filePlayer = player
        playResult = result
        try {
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            player.setOnPreparedListener {
                if (filePlayer === player) {
                    handler!!.removeCallbacks(preparationStalled)
                    player.start()
                    val duration = player.duration.toLong()
                    handler!!.postDelayed(
                        playbackStalled,
                        (if (duration > 0) duration else UNKNOWN_DURATION_MS) + STALL_TIMEOUT_MS,
                    )
                }
            }
            player.setOnCompletionListener {
                if (filePlayer === player) finishPlayback(1)
            }
            player.setOnErrorListener { _, what, extra ->
                if (filePlayer === player) {
                    finishPlayback(null, "MediaPlayer error $what ($extra)")
                }
                true
            }
            player.setDataSource(path)
            handler!!.postDelayed(preparationStalled, PREPARE_TIMEOUT_MS)
            player.prepareAsync()
        } catch (e: Exception) {
            finishPlayback(null, e.toString())
        }
    }

    /** Releases the file player, if any, and completes its call. */
    private fun finishPlayback(success: Int?, error: String? = null) {
        val player = filePlayer ?: return
        val result = playResult
        filePlayer = null
        playResult = null
        handler!!.removeCallbacks(preparationStalled)
        handler!!.removeCallbacks(playbackStalled)
        // MediaPlayer.release() performs blocking Binder IPC to mediaserver.
        if (!runOnExecutor(mediaExecutor) {
            try {
                player.release()
            } catch (e: Exception) {
                Log.d(tag, "MediaPlayer.release: " + e.message)
            }
        }) {
            player.release()
        }
        if (success != null) {
            result?.success(success)
        } else {
            result?.error("PlaybackError", error, null)
        }
    }

    private val maxSpeechInputLength: Int
        get() = TextToSpeech.getMaxSpeechInputLength()

    private fun synthesizeToFile(
        engine: TextToSpeech,
        text: String,
        path: String,
        utteranceId: String,
        params: Bundle,
    ): Boolean {
        params.putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, utteranceId)
        val result = engine.synthesizeToFile(text, params, File(path), utteranceId)
        if (result == TextToSpeech.SUCCESS) {
            Log.d(tag, "Successfully created file : $path")
        } else {
            Log.d(tag, "Failed creating file : $path")
        }
        return result == TextToSpeech.SUCCESS
    }

    private fun invokeMethod(method: String, arguments: Any) {
        handler!!.post {
            if (methodChannel != null) methodChannel!!.invokeMethod(
                method,
                arguments
            )
        }
    }

    private fun ismServiceConnectionUsable(tts: TextToSpeech?): Boolean {
        var isBindConnection = true
        if (tts == null) {
            return false
        }
        val fields: Array<Field> = tts.javaClass.declaredFields
        for (j in fields.indices) {
            fields[j].isAccessible = true
            if ("mServiceConnection" == fields[j].name && "android.speech.tts.TextToSpeech\$Connection" == fields[j].type.name) {
                try {
                    if (fields[j][tts] == null) {
                        isBindConnection = false
                        Log.e(tag, "*******TTS -> mServiceConnection == null*******")
                    }
                } catch (e: IllegalArgumentException) {
                    e.printStackTrace()
                } catch (e: IllegalAccessException) {
                    e.printStackTrace()
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }
        return isBindConnection
    }

    // Method to set AudioAttributes for navigation usage
    private fun setAudioAttributesForNavigation() {
        if (tts != null) {
            val audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            tts!!.setAudioAttributes(audioAttributes)
        }
    }

    private fun requestAudioFocus() {
        audioManager = context?.getSystemService(Context.AUDIO_SERVICE) as AudioManager

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setOnAudioFocusChangeListener { /* opcional para monitorar mudanças de foco */ }
                .build()
            audioManager?.requestAudioFocus(audioFocusRequest!!)
        } else {
            // minSdk is 24; AudioFocusRequest needs API 26.
            @Suppress("DEPRECATION")
            audioManager?.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        }
    }

    private fun releaseAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest?.let { audioManager?.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            audioManager?.abandonAudioFocus(null)
        }
    }
}
