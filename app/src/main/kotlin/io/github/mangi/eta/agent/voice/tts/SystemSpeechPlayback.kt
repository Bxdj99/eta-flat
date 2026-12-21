package io.github.mangi.eta.agent.voice.tts

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.os.Bundle
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.voice.audio.SpeechErrorCode
import io.github.mangi.eta.agent.voice.audio.SpeechFailure
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.data.model.SpeechSettings
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

internal fun openSystemTtsSettings(context: Context): Boolean {
    val candidates = listOf(
        Intent("com.android.settings.TTS_SETTINGS"),
        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
        Intent(Settings.ACTION_SETTINGS),
    )
    for (intent in candidates) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
            return true
        } catch (_: ActivityNotFoundException) {
            continue
        } catch (_: SecurityException) {
            continue
        }
    }
    return false
}

internal fun splitForSystemTts(chunks: List<String>, maxLength: Int): List<String> {
    val limit = maxLength.coerceAtLeast(256)
    val out = ArrayList<String>(chunks.size)
    for (raw in chunks) {
        val text = raw.trim()
        if (text.isEmpty()) continue
        var start = 0
        while (start < text.length) {
            val end = (start + limit).coerceAtMost(text.length)
            out += text.substring(start, end)
            start = end
        }
    }
    return out
}

internal suspend fun playSystemSpeech(
    context: Context,
    settings: SpeechSettings,
    chunks: List<String>,
    onFirstAudio: () -> Unit,
) {
    val appContext = context.applicationContext
    val initStatus = CompletableDeferred<Int>()
    val tts = withContext(Dispatchers.Main.immediate) {
        TextToSpeech(appContext) { status ->
            if (initStatus.isActive) initStatus.complete(status)
        }
    }
    try {
        val status = runCatching { withTimeout(8_000L) { initStatus.await() } }
            .getOrDefault(TextToSpeech.ERROR)
        val hasEngine = runCatching { !tts.engines.isNullOrEmpty() }.getOrDefault(false)
        if (status != TextToSpeech.SUCCESS || !hasEngine) {
            throw SpeechFailure(
                SpeechErrorCode.CONFIGURATION,
                AppStrings.get(
                    R.string.voice_i18n_system_tts_unavailable,
                    "当前手机未检测到可用的系统语音播报引擎，请在系统文字转语音设置中启用或安装语音引擎",
                ),
            )
        }
        tts.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
        tts.setSpeechRate(settings.systemTts.speechRate.coerceIn(0.5f, 2.0f))
        tts.setPitch(settings.systemTts.pitch.coerceIn(0.5f, 2.0f))
        val preferredLocale = listOf(Locale.getDefault(), Locale.SIMPLIFIED_CHINESE, Locale.US)
            .firstOrNull { locale ->
                runCatching { tts.isLanguageAvailable(locale) >= TextToSpeech.LANG_AVAILABLE }
                    .getOrDefault(false)
            }
        if (preferredLocale != null) {
            runCatching { tts.language = preferredLocale }
        }

        val maxLen = runCatching { TextToSpeech.getMaxSpeechInputLength() }.getOrDefault(3_500)
        val segments = splitForSystemTts(chunks, maxLen)
        val firstStarted = AtomicBoolean(false)
        val activeUtterance = AtomicReference<Pair<String, CompletableDeferred<Unit>>?>(null)

        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                if (firstStarted.compareAndSet(false, true)) onFirstAudio()
            }

            override fun onDone(utteranceId: String?) {
                val active = activeUtterance.get()
                if (active != null && utteranceId == active.first) {
                    active.second.complete(Unit)
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                val active = activeUtterance.get()
                if (active != null && utteranceId == active.first) {
                    active.second.completeExceptionally(
                        SpeechFailure(
                            SpeechErrorCode.AUDIO,
                            AppStrings.get(R.string.voice_i18n_system_tts_failed, "系统语音播报失败，请检查系统语音引擎"),
                        ),
                    )
                }
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                val active = activeUtterance.get()
                if (active != null && utteranceId == active.first) {
                    active.second.completeExceptionally(
                        SpeechFailure(
                            SpeechErrorCode.AUDIO,
                            AppStrings.get(
                                R.string.voice_i18n_system_tts_failed_code,
                                "系统语音播报失败（错误码 %1\$d）",
                                errorCode,
                            ),
                        ),
                    )
                }
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                val active = activeUtterance.get()
                if (active != null && utteranceId == active.first) {
                    active.second.cancel()
                }
            }
        })

        for (segment in segments) {
            val id = "eta-tts-" + UUID.randomUUID().toString()
            val done = CompletableDeferred<Unit>()
            activeUtterance.set(id to done)
            val enqueue = tts.speak(segment, TextToSpeech.QUEUE_FLUSH, Bundle(), id)
            if (enqueue != TextToSpeech.SUCCESS) {
                throw SpeechFailure(
                    SpeechErrorCode.AUDIO,
                    AppStrings.get(R.string.voice_i18n_system_tts_failed, "系统语音播报失败，请检查系统语音引擎"),
                )
            }
            done.await()
        }
    } finally {
        runCatching { tts.stop() }
        runCatching { tts.shutdown() }
    }
}
