package io.github.mangi.eta.agent.voice.asr

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.voice.audio.SpeechErrorCode
import io.github.mangi.eta.agent.voice.audio.SpeechFailure
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.data.model.SpeechSettings
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

internal interface SystemSpeechControl {
    fun stopListening()
    fun cancel()
}

internal suspend fun recognizeSystemSpeech(
    context: Context,
    settings: SpeechSettings,
    endpointSilenceMs: Int,
    onControl: (SystemSpeechControl) -> Unit,
    onReady: () -> Unit,
    onLevel: (Float) -> Unit,
    onPreview: (String) -> Unit,
    onRecognizing: () -> Unit,
): String = withTimeout(90_000L) {
    withContext(Dispatchers.Main.immediate) {
        val recognizer = runCatching { SystemSpeechRecognizer.create(context) }.getOrNull()
            ?: throw SpeechFailure(
                SpeechErrorCode.CONFIGURATION,
                AppStrings.get(
                    R.string.voice_i18n_system_asr_unavailable,
                    "当前手机未检测到可用的系统语音识别服务，请在系统设置中启用语音输入服务或切换云端服务",
                ),
            )
        val outcome = CompletableDeferred<String>()
        var lastPartial = ""
        var destroyed = false

        fun destroyRecognizer() {
            if (destroyed) return
            destroyed = true
            runCatching { recognizer.cancel() }
            runCatching { recognizer.destroy() }
        }

        val control = object : SystemSpeechControl {
            override fun stopListening() {
                if (!destroyed) runCatching { recognizer.stopListening() }
            }

            override fun cancel() {
                outcome.cancel()
                destroyRecognizer()
            }
        }
        onControl(control)

        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (!outcome.isActive) return
                onReady()
            }

            override fun onBeginningOfSpeech() = Unit

            override fun onRmsChanged(rmsdB: Float) {
                if (!outcome.isActive) return
                onLevel(((rmsdB + 2f) / 12f).coerceIn(0f, 1f))
            }

            override fun onBufferReceived(buffer: ByteArray?) = Unit

            override fun onEndOfSpeech() {
                if (!outcome.isActive) return
                onRecognizing()
            }

            override fun onError(error: Int) {
                if (!outcome.isActive) return
                val recoverableNoSpeech = error == SpeechRecognizer.ERROR_NO_MATCH ||
                    error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                if (recoverableNoSpeech && lastPartial.isNotBlank()) {
                    outcome.complete(lastPartial)
                    return
                }
                outcome.completeExceptionally(mapSystemAsrError(error))
            }

            override fun onResults(results: Bundle?) {
                if (!outcome.isActive) return
                val best = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull { it.isNotBlank() }
                    ?.trim()
                    .orEmpty()
                outcome.complete(best.ifBlank { lastPartial })
            }

            override fun onPartialResults(partialResults: Bundle?) {
                if (!outcome.isActive) return
                val partial = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull { it.isNotBlank() }
                    ?.trim()
                    .orEmpty()
                if (partial.isNotEmpty()) {
                    lastPartial = partial
                    onPreview(partial)
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            val langTag = settings.language.trim().ifEmpty { Locale.getDefault().toLanguageTag() }
            if (langTag.isNotEmpty()) {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag)
            }
            if (endpointSilenceMs > 0) {
                val silence = endpointSilenceMs.toLong()
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, silence)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, silence)
            }
        }

        try {
            recognizer.startListening(intent)
            outcome.await()
        } finally {
            destroyRecognizer()
        }
    }
}

private fun mapSystemAsrError(error: Int): SpeechFailure = when (error) {
    SpeechRecognizer.ERROR_AUDIO -> SpeechFailure(
        SpeechErrorCode.AUDIO,
        AppStrings.get(R.string.voice_i18n_system_asr_audio_error, "系统录音异常，请检查麦克风是否被占用"),
    )
    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> SpeechFailure(
        SpeechErrorCode.AUDIO,
        AppStrings.get(R.string.voice_i18n_system_asr_permission, "缺少麦克风权限，无法启动系统语音识别"),
    )
    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> SpeechFailure(
        SpeechErrorCode.NETWORK,
        AppStrings.get(R.string.voice_i18n_system_asr_network, "系统语音服务网络连接失败，请稍后重试"),
    )
    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> SpeechFailure(
        SpeechErrorCode.SERVER,
        AppStrings.get(R.string.voice_i18n_system_asr_busy, "系统语音识别正忙，请稍后再试"),
    )
    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> SpeechFailure(
        SpeechErrorCode.CONFIGURATION,
        AppStrings.get(R.string.voice_i18n_system_asr_language, "系统语音服务暂不支持当前语言，请检查系统语音包"),
    )
    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> SpeechFailure(
        SpeechErrorCode.NO_SPEECH,
        AppStrings.get(R.string.voice_i18n_no_speech_recognized, "没有识别到语音，请重试"),
    )
    else -> SpeechFailure(
        SpeechErrorCode.SERVER,
        AppStrings.get(R.string.voice_i18n_system_asr_failed_code, "系统语音识别失败（错误码 %1\$d）", error),
    )
}
