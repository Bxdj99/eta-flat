package io.github.mangi.eta.data.update

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * 更新检查持久化接口，便于单测替换，不依赖 Android [SharedPreferences]。
 */
internal interface AppUpdateStore {
    var lastSuccessfulCheckMs: Long
    var dismissedVersionCode: Long
    var dismissedVersionName: String
    var promptedVersionCode: Long
    var promptedVersionName: String
}

private class SharedPreferencesAppUpdateStore(context: Context) : AppUpdateStore {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override var lastSuccessfulCheckMs: Long
        get() = prefs.getLong(KEY_LAST_CHECK_MS, 0L)
        set(value) {
            prefs.edit().putLong(KEY_LAST_CHECK_MS, value).apply()
        }

    override var dismissedVersionCode: Long
        get() = prefs.getLong(KEY_DISMISSED_VERSION_CODE, 0L)
        set(value) {
            prefs.edit().putLong(KEY_DISMISSED_VERSION_CODE, value).apply()
        }

    override var dismissedVersionName: String
        get() = prefs.getString(KEY_DISMISSED_VERSION_NAME, "").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_DISMISSED_VERSION_NAME, value).apply()
        }

    override var promptedVersionCode: Long
        get() = prefs.getLong(KEY_PROMPTED_VERSION_CODE, 0L)
        set(value) {
            prefs.edit().putLong(KEY_PROMPTED_VERSION_CODE, value).apply()
        }

    override var promptedVersionName: String
        get() = prefs.getString(KEY_PROMPTED_VERSION_NAME, "").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_PROMPTED_VERSION_NAME, value).apply()
        }

    private companion object {
        const val PREFS_NAME = "eta_update_check"
        const val KEY_LAST_CHECK_MS = "last_successful_check_ms"
        const val KEY_DISMISSED_VERSION_CODE = "dismissed_version_code"
        const val KEY_DISMISSED_VERSION_NAME = "dismissed_version_name"
        const val KEY_PROMPTED_VERSION_CODE = "prompted_version_code"
        const val KEY_PROMPTED_VERSION_NAME = "prompted_version_name"
    }
}

internal data class AppUpdateBadgeState(
    val availableRelease: AppLatestRelease? = null,
    val showBadge: Boolean = false,
    val showStartupDialog: Boolean = false,
    val isChecking: Boolean = false,
)

internal sealed interface ManualUpdateCheckResult {
    data class Available(val release: AppLatestRelease) : ManualUpdateCheckResult
    data object UpToDate : ManualUpdateCheckResult
    data object Failed : ManualUpdateCheckResult
}

internal class AppUpdateController(
    private val store: AppUpdateStore,
    private val fetcher: () -> AppLatestRelease = AppUpdateChecker::fetchLatest,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val cooldownMs: Long = SILENT_CHECK_COOLDOWN_MS,
) {
    private val _stateFlow = MutableStateFlow(AppUpdateBadgeState())
    val stateFlow: StateFlow<AppUpdateBadgeState> = _stateFlow.asStateFlow()

    @Volatile
    private var silentCheckAttemptedInProcess: Boolean = false

    suspend fun checkSilentlyIfDue(
        currentVersionName: String,
        currentVersionCode: Long,
    ) {
        if (silentCheckAttemptedInProcess) return
        val nowMs = clock()
        val lastCheckMs = store.lastSuccessfulCheckMs
        if (lastCheckMs > 0L && nowMs - lastCheckMs < cooldownMs) {
            return
        }
        silentCheckAttemptedInProcess = true

        val release = try {
            withContext(ioDispatcher) { fetcher() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            return
        }

        store.lastSuccessfulCheckMs = clock()
        applyFetchedRelease(
            release = release,
            currentVersionName = currentVersionName,
            currentVersionCode = currentVersionCode,
            allowStartupDialog = true,
        )
    }

    suspend fun checkManually(
        currentVersionName: String,
        currentVersionCode: Long,
    ): ManualUpdateCheckResult {
        _stateFlow.value = _stateFlow.value.copy(isChecking = true)
        val release = try {
            withContext(ioDispatcher) { fetcher() }
        } catch (cancelled: CancellationException) {
            _stateFlow.value = _stateFlow.value.copy(isChecking = false)
            throw cancelled
        } catch (_: Throwable) {
            _stateFlow.value = _stateFlow.value.copy(isChecking = false)
            return ManualUpdateCheckResult.Failed
        }

        store.lastSuccessfulCheckMs = clock()
        val hasNewer = applyFetchedRelease(
            release = release,
            currentVersionName = currentVersionName,
            currentVersionCode = currentVersionCode,
            allowStartupDialog = false,
        )
        return if (hasNewer) {
            ManualUpdateCheckResult.Available(release)
        } else {
            ManualUpdateCheckResult.UpToDate
        }
    }

    fun markStartupDialogShown(release: AppLatestRelease) {
        if (release.versionCode > 0L) {
            store.promptedVersionCode = maxOf(store.promptedVersionCode, release.versionCode)
        }
        if (release.version.isNotBlank()) {
            store.promptedVersionName = release.version
        }
        _stateFlow.value = _stateFlow.value.copy(showStartupDialog = false)
    }

    fun dismissUpdate(release: AppLatestRelease) {
        if (release.versionCode > 0L) {
            store.dismissedVersionCode = maxOf(store.dismissedVersionCode, release.versionCode)
            store.promptedVersionCode = maxOf(store.promptedVersionCode, release.versionCode)
        }
        if (release.version.isNotBlank()) {
            store.dismissedVersionName = release.version
            store.promptedVersionName = release.version
        }
        val current = _stateFlow.value
        _stateFlow.value = current.copy(showBadge = false, showStartupDialog = false)
    }

    private fun applyFetchedRelease(
        release: AppLatestRelease,
        currentVersionName: String,
        currentVersionCode: Long,
        allowStartupDialog: Boolean,
    ): Boolean {
        val isNewer = AppUpdateChecker.isNewer(
            release = release,
            currentVersionName = currentVersionName,
            currentVersionCode = currentVersionCode,
        )
        if (!isNewer) {
            _stateFlow.value = AppUpdateBadgeState(
                availableRelease = null,
                showBadge = false,
                showStartupDialog = false,
                isChecking = false,
            )
            return false
        }
        val dismissed = isDismissed(release)
        val shouldPopup = allowStartupDialog && !dismissed && !isPrompted(release)
        _stateFlow.value = AppUpdateBadgeState(
            availableRelease = release,
            showBadge = !dismissed,
            showStartupDialog = shouldPopup,
            isChecking = false,
        )
        return true
    }

    private fun isDismissed(release: AppLatestRelease): Boolean {
        if (release.versionCode > 0L && store.dismissedVersionCode > 0L) {
            return release.versionCode <= store.dismissedVersionCode
        }
        return release.version.isNotBlank() && release.version == store.dismissedVersionName
    }

    private fun isPrompted(release: AppLatestRelease): Boolean {
        if (release.versionCode > 0L && store.promptedVersionCode > 0L) {
            return release.versionCode <= store.promptedVersionCode
        }
        return release.version.isNotBlank() && release.version == store.promptedVersionName
    }

    companion object {
        const val SILENT_CHECK_COOLDOWN_MS = 12L * 60L * 60L * 1000L
    }
}

/**
 * 进程级应用更新调度单例：支持启动冷却静默检更、克制红点与版本忽略。
 */
internal object AppUpdateManager {
    @Volatile
    private var controller: AppUpdateController? = null

    private val fallbackStateFlow = MutableStateFlow(AppUpdateBadgeState())

    val stateFlow: StateFlow<AppUpdateBadgeState>
        get() = controller?.stateFlow ?: fallbackStateFlow.asStateFlow()

    fun init(context: Context) {
        if (controller != null) return
        synchronized(this) {
            if (controller == null) {
                controller = AppUpdateController(
                    store = SharedPreferencesAppUpdateStore(context),
                )
            }
        }
    }

    suspend fun checkSilentlyIfDue(
        currentVersionName: String,
        currentVersionCode: Long,
    ) {
        controller?.checkSilentlyIfDue(currentVersionName, currentVersionCode)
    }

    suspend fun checkManually(
        currentVersionName: String,
        currentVersionCode: Long,
    ): ManualUpdateCheckResult {
        val active = controller ?: return runCatching {
            val release = withContext(Dispatchers.IO) { AppUpdateChecker.fetchLatest() }
            if (AppUpdateChecker.isNewer(release, currentVersionName, currentVersionCode)) {
                ManualUpdateCheckResult.Available(release)
            } else {
                ManualUpdateCheckResult.UpToDate
            }
        }.getOrElse { err ->
            if (err is CancellationException) throw err
            ManualUpdateCheckResult.Failed
        }
        return active.checkManually(currentVersionName, currentVersionCode)
    }

    fun markStartupDialogShown(release: AppLatestRelease) {
        controller?.markStartupDialogShown(release)
    }

    fun dismissUpdate(release: AppLatestRelease) {
        controller?.dismissUpdate(release)
    }
}
