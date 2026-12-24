package io.github.mangi.eta.agent.voice.asr

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.provider.Settings
import android.speech.RecognitionService
import android.speech.SpeechRecognizer

internal data class SystemAsrAvailability(
    val available: Boolean,
    val onDeviceOnly: Boolean,
    val serviceLabel: String?,
)

internal object SystemSpeechRecognizer {
    fun inspectAvailability(context: Context): SystemAsrAvailability {
        val appContext = context.applicationContext
        val external = runCatching { resolveExternalService(appContext) }.getOrNull()
        if (external != null) {
            val label = runCatching {
                val pm = appContext.packageManager
                val serviceInfo = pm.getServiceInfo(external, PackageManager.ComponentInfoFlags.of(0L))
                serviceInfo.loadLabel(pm).toString().takeIf { it.isNotBlank() }
                    ?: serviceInfo.applicationInfo?.loadLabel(pm)?.toString()?.takeIf { it.isNotBlank() }
                    ?: external.packageName
            }.getOrDefault(external.packageName)
            return SystemAsrAvailability(available = true, onDeviceOnly = false, serviceLabel = label)
        }
        val onDevice = runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext) }.getOrDefault(false)
        return SystemAsrAvailability(available = onDevice, onDeviceOnly = onDevice, serviceLabel = null)
    }

    fun create(context: Context): SpeechRecognizer? {
        val appContext = context.applicationContext
        resolveExternalService(appContext)?.let { component ->
            return SpeechRecognizer.createSpeechRecognizer(appContext, component)
        }
        return if (SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext)) {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext)
        } else {
            null
        }
    }

    internal fun resolveExternalService(context: Context): ComponentName? {
        val configured = Settings.Secure.getString(
            context.contentResolver,
            VOICE_RECOGNITION_SERVICE,
        )?.let(ComponentName::unflattenFromString)
        val services = context.packageManager.queryIntentServices(
            Intent(RecognitionService.SERVICE_INTERFACE),
            PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong()),
        )
        return selectExternalService(services, context.packageName, configured)
    }

    internal fun selectExternalService(
        services: List<ResolveInfo>,
        ownPackage: String,
        configured: ComponentName?,
    ): ComponentName? = services
            .asSequence()
            .mapNotNull { it.serviceInfo }
            .filter {
                it.packageName != ownPackage && it.exported && it.enabled &&
                    it.applicationInfo?.enabled != false
            }
            .filter {
                val component = ComponentName(it.packageName, it.name)
                component == configured ||
                    it.permission == "android.permission.BIND_SPEECH_RECOGNITION_SERVICE"
            }
            .sortedWith(
                compareByDescending<android.content.pm.ServiceInfo> {
                    ComponentName(it.packageName, it.name) == configured
                }.thenByDescending {
                    (it.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM != 0
                },
            )
            .map { ComponentName(it.packageName, it.name) }
            .firstOrNull()

    private const val VOICE_RECOGNITION_SERVICE = "voice_recognition_service"
}
