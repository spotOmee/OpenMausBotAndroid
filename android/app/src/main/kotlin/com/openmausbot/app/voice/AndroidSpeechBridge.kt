package com.openmausbot.app.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class VoiceDescriptor(
    val id: String,
    val label: String,
    val description: String? = null,
)

class AndroidSpeechBridge(private val context: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var lastPartial: String = ""

    @Volatile
    var onTranscript: ((partial: Boolean, text: String, error: String?) -> Unit)? = null

    @Volatile
    var onSpeechEnd: ((code: Int?, reason: String?, message: String?) -> Unit)? = null

    private var tts: TextToSpeech? = null
    private var ttsReady = CompletableDeferred<Boolean>()
    private val pendingSynth = ConcurrentHashMap<String, CompletableDeferred<ByteArray>>()
    private val pendingSynthFiles = ConcurrentHashMap<String, File>()

    fun isDictationAvailable(): Boolean = SpeechRecognizer.isRecognitionAvailable(context)

    fun startDictation(endpointMs: Long?) {
        mainHandler.post {
            runCatching {
                recognizer?.destroy()
                val sr = SpeechRecognizer.createSpeechRecognizer(context)
                recognizer = sr
                lastPartial = ""
                sr.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}

                    override fun onError(error: Int) {
                        val reason = when (error) {
                            SpeechRecognizer.ERROR_AUDIO -> "audio"
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "permission"
                            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "silence"
                            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "network"
                            else -> "error"
                        }
                        if (lastPartial.isNotBlank() && error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                            onTranscript?.invoke(false, lastPartial, null)
                        }
                        onSpeechEnd?.invoke(error, reason, null)
                    }

                    override fun onResults(results: Bundle?) {
                        val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                        if (text.isNotBlank()) {
                            onTranscript?.invoke(false, text, null)
                        } else if (lastPartial.isNotBlank()) {
                            onTranscript?.invoke(false, lastPartial, null)
                        }
                        onSpeechEnd?.invoke(0, "completed", null)
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                        if (text.isNotBlank()) {
                            lastPartial = text
                            onTranscript?.invoke(true, text, null)
                        }
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })

                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                    if (endpointMs != null && endpointMs > 0) {
                        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, endpointMs)
                        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, endpointMs)
                    }
                }
                sr.startListening(intent)
            }.onFailure { err ->
                onTranscript?.invoke(false, "", err.message ?: "Speech recognition unavailable")
                onSpeechEnd?.invoke(-1, "unavailable", err.message)
            }
        }
    }

    fun finishDictation() {
        mainHandler.post { runCatching { recognizer?.stopListening() } }
    }

    fun stopDictation() {
        mainHandler.post {
            runCatching {
                recognizer?.cancel()
                recognizer?.destroy()
                recognizer = null
            }
            onSpeechEnd?.invoke(0, "stopped", null)
        }
    }

    private suspend fun ensureTts(): TextToSpeech? {
        tts?.let {
            if (ttsReady.isCompleted && ttsReady.await()) return it
        }
        val deferred = CompletableDeferred<Boolean>()
        ttsReady = deferred
        mainHandler.post {
            var engine: TextToSpeech? = null
            engine = TextToSpeech(context) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    engine?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {}
                        override fun onDone(utteranceId: String?) {
                            if (utteranceId == null) return
                            val file = pendingSynthFiles.remove(utteranceId)
                            val wait = pendingSynth.remove(utteranceId)
                            val bytes = file?.takeIf { it.isFile }?.readBytes() ?: ByteArray(0)
                            file?.delete()
                            wait?.complete(bytes)
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            onError(utteranceId, -1)
                        }

                        override fun onError(utteranceId: String?, errorCode: Int) {
                            if (utteranceId == null) return
                            pendingSynthFiles.remove(utteranceId)?.delete()
                            pendingSynth.remove(utteranceId)?.completeExceptionally(
                                IllegalStateException("Android TTS failed ($errorCode)"),
                            )
                        }
                    })
                    tts = engine
                    deferred.complete(true)
                } else {
                    deferred.complete(false)
                }
            }
        }
        val ok = withTimeoutOrNull(8_000) { deferred.await() } ?: false
        return if (ok) tts else null
    }

    suspend fun listVoices(): List<VoiceDescriptor> {
        val engine = ensureTts() ?: return emptyList()
        val voices = runCatching { engine.voices }.getOrNull() ?: return emptyList()
        return voices
            .sortedWith(compareBy({ it.locale.language }, { it.isNetworkConnectionRequired }, { it.name }))
            .map { voice ->
                val mode = if (voice.isNetworkConnectionRequired) "network" else "on-device"
                VoiceDescriptor(
                    id = voice.name,
                    label = "${voice.locale.displayName} (${voice.name.substringAfterLast("-")})",
                    description = "${voice.locale.toLanguageTag()} · $mode",
                )
            }
    }

    suspend fun synthesizeWav(text: String, voiceId: String?): ByteArray {
        val engine = ensureTts() ?: throw IllegalStateException("Android TextToSpeech is unavailable")
        if (!voiceId.isNullOrBlank()) {
            engine.voices?.firstOrNull { it.name == voiceId }?.let { engine.voice = it }
        }
        val utteranceId = UUID.randomUUID().toString()
        val outFile = File(context.cacheDir, "tts_$utteranceId.wav")
        val wait = CompletableDeferred<ByteArray>()
        pendingSynth[utteranceId] = wait
        pendingSynthFiles[utteranceId] = outFile

        val status = engine.synthesizeToFile(text, Bundle(), outFile, utteranceId)
        if (status != TextToSpeech.SUCCESS) {
            pendingSynth.remove(utteranceId)
            pendingSynthFiles.remove(utteranceId)?.delete()
            throw IllegalStateException("TextToSpeech synthesizeToFile failed ($status)")
        }
        return withTimeoutOrNull(25_000) { wait.await() }
            ?: run {
                pendingSynth.remove(utteranceId)
                pendingSynthFiles.remove(utteranceId)?.delete()
                throw IllegalStateException("TextToSpeech synthesis timed out")
            }
    }
}
