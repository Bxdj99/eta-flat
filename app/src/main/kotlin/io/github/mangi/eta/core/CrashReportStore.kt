package io.github.mangi.eta.core

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import android.provider.Settings
import androidx.core.content.FileProvider
import io.github.mangi.eta.BuildConfig
import io.github.mangi.eta.R
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.system.exitProcess

/**
 * 纯本地崩溃捕获、脱敏运行面包屑与诊断包导出中心（零第三方 SDK）。
 */
internal object CrashReportStore {

    private const val MAX_BREADCRUMBS = 150
    private const val MAX_REPORT_FILES = 10
    private const val CRASH_GUARD_PREFS = "eta_crash_guard"
    private const val KEY_LAST_CRASH_UI_AT = "last_crash_ui_at"
    private const val KEY_LAST_EXIT_REASON_TS = "last_exit_reason_ts"
    private const val KEY_UNREAD_CRASH_FILE = "unread_crash_file"
    private const val CRASH_GUARD_COOLDOWN_MS = 3_000L
    private const val CRASH_DIR = "crash_reports"
    private const val DIAGNOSTIC_DIR = "diagnostics"
    private const val CRASH_CHANNEL_ID = "eta_crash_report"
    internal const val CRASH_NOTIFICATION_ID = 0x457401
    private const val MAX_EXIT_TRACE_BYTES = 16 * 1024

    @Volatile
    private var installed = false

    private val breadcrumbLock = Any()
    private val breadcrumbs = ArrayDeque<String>(MAX_BREADCRUMBS)
    private val timestampFormat = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    }

    fun install(
        application: Application,
        crashActivityClassName: String = "io.github.mangi.eta.ui.screens.crash.CrashReportActivity",
    ) {
        if (Build.FINGERPRINT.equals("robolectric", ignoreCase = true)) return
        val processName = runCatching { Application.getProcessName() }.getOrDefault("")
        if (processName.endsWith(":crash")) return
        if (installed) return
        synchronized(this) {
            if (installed) return
            installed = true
            val appContext = application.applicationContext
            val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                val reportFile = runCatching {
                    persistJavaCrash(appContext, processName.ifBlank { appContext.packageName }, thread, throwable)
                }.getOrNull()
                val headline = "${throwable::class.java.simpleName}: ${throwable.message.orEmpty().take(160)}"
                val displayPath = resolveDisplayLogPath(appContext, reportFile?.name.orEmpty())
                if (reportFile != null) {
                    postCrashNotification(appContext, reportFile, displayPath, headline)
                }
                val launchedCrashUi = reportFile != null &&
                    tryLaunchCrashFeedback(appContext, reportFile, displayPath, headline)
                if (launchedCrashUi) {
                    runCatching { Process.killProcess(Process.myPid()) }
                    exitProcess(10)
                } else if (previousHandler != null) {
                    previousHandler.uncaughtException(thread, throwable)
                } else {
                    runCatching { Process.killProcess(Process.myPid()) }
                    exitProcess(10)
                }
            }
        }
    }

    fun recordBreadcrumb(level: String, message: String) {
        if (message.isBlank()) return
        val sanitized = sanitizeSensitiveText(message).take(260)
        val ts = timestampFormat.get()?.format(Date()) ?: System.currentTimeMillis().toString()
        val entry = "$ts [$level] $sanitized"
        synchronized(breadcrumbLock) {
            if (breadcrumbs.size >= MAX_BREADCRUMBS) {
                breadcrumbs.removeFirst()
            }
            breadcrumbs.addLast(entry)
        }
    }

    fun recordRoute(routeName: String) {
        recordBreadcrumb("NAV", "route=$routeName")
    }

    internal fun snapshotBreadcrumbs(): List<String> = synchronized(breadcrumbLock) {
        breadcrumbs.toList()
    }

    internal fun sanitizeSensitiveText(input: String): String {
        var out = input.replace('\r', ' ').replace('\n', ' ')
        out = BEARER_REGEX.replace(out, "Bearer [REDACTED]")
        out = KEY_PREFIX_REGEX.replace(out, "[REDACTED_KEY]")
        out = AUTH_HEADER_REGEX.replace(out) { "${it.groupValues[1]}: [REDACTED]" }
        out = SECRET_KV_REGEX.replace(out) { "${it.groupValues[1]}=[REDACTED]" }
        return out.trim()
    }

    fun checkSystemExitCrash(context: Context) {
        val appContext = context.applicationContext
        val am = appContext.getSystemService(ActivityManager::class.java) ?: return
        val reasons = runCatching {
            am.getHistoricalProcessExitReasons(appContext.packageName, 0, 5)
        }.getOrNull().orEmpty()
        val prefs = appContext.getSharedPreferences(CRASH_GUARD_PREFS, Context.MODE_PRIVATE)
        val lastSeenTs = prefs.getLong(KEY_LAST_EXIT_REASON_TS, 0L)
        val candidate = reasons.firstOrNull { info ->
            info.timestamp > lastSeenTs && isUnexpectedExitReason(info.reason)
        } ?: return

        prefs.edit().putLong(KEY_LAST_EXIT_REASON_TS, candidate.timestamp).apply()

        // 若刚刚 Java 崩溃已落盘并记录在最近窗口内，不重复制造双份提醒
        val latestCrashAt = listReportFiles(appContext).firstOrNull()?.lastModified() ?: 0L
        if (kotlin.math.abs(candidate.timestamp - latestCrashAt) <= 5_000L &&
            candidate.reason == ApplicationExitInfo.REASON_CRASH
        ) {
            return
        }

        val reasonName = exitReasonLabel(candidate.reason)
        val traceSnippet = runCatching {
            candidate.traceInputStream?.use { stream ->
                val buf = ByteArray(MAX_EXIT_TRACE_BYTES)
                val n = stream.read(buf)
                if (n > 0) String(buf, 0, n, Charsets.UTF_8) else ""
            }
        }.getOrNull().orEmpty()

        val reportText = buildString {
            append(buildEnvironmentHeader(appContext, candidate.processName))
            append("ExitReason: ").append(reasonName).append(" (code=").append(candidate.reason).append(")\n")
            append("ExitStatus: ").append(candidate.status).append('\n')
            append("ExitTimestamp: ").append(formatTime(candidate.timestamp)).append('\n')
            candidate.description?.takeIf { it.isNotBlank() }?.let {
                append("Description: ").append(sanitizeSensitiveText(it)).append('\n')
            }
            if (traceSnippet.isNotBlank()) {
                append("\n--- System Trace ---\n")
                append(traceSnippet)
                append('\n')
            }
            appendBreadcrumbsSection(this)
        }
        val file = writeReportFile(appContext, "exit_${candidate.timestamp}.txt", reportText)
        if (file != null) {
            prefs.edit().putString(KEY_UNREAD_CRASH_FILE, file.name).apply()
        }
    }

    fun peekUnreadCrash(context: Context): CrashReportSummary? {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(CRASH_GUARD_PREFS, Context.MODE_PRIVATE)
        val name = prefs.getString(KEY_UNREAD_CRASH_FILE, null)?.takeIf { it.isNotBlank() } ?: return null
        val file = File(crashDir(appContext), name)
        if (!file.isFile) {
            prefs.edit().remove(KEY_UNREAD_CRASH_FILE).apply()
            return null
        }
        val content = runCatching { file.readText(Charsets.UTF_8) }.getOrNull().orEmpty()
        if (content.isBlank()) return null
        val headline = content.lineSequence()
            .firstOrNull { line ->
                line.startsWith("Exception:") || line.startsWith("ExitReason:")
            }
            ?.trim()
            ?: "Unexpected termination"
        return CrashReportSummary(
            fileName = file.name,
            headline = headline,
            reportText = content,
            createdAtMs = file.lastModified(),
            displayPath = resolveDisplayLogPath(appContext, file.name),
        )
    }

    fun markUnreadCrashHandled(context: Context) {
        context.applicationContext
            .getSharedPreferences(CRASH_GUARD_PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_UNREAD_CRASH_FILE)
            .apply()
    }

    fun listReports(context: Context): List<File> = listReportFiles(context.applicationContext)

    fun buildEnvironmentSummaryText(): String = buildString {
        append("App: Eta Flat ").append(BuildConfig.VERSION_NAME)
        append(" (").append(BuildConfig.VERSION_CODE).append(")\n")
        append("Package: ").append(BuildConfig.APPLICATION_ID).append('\n')
        append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
        append(" (").append(Build.DEVICE).append(")\n")
        append("Android: ").append(Build.VERSION.RELEASE)
        append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
        append("Fingerprint: ").append(Build.DISPLAY)
    }

    fun buildDiagnosticBundleText(context: Context): String {
        val appContext = context.applicationContext
        val latestFile = listReportFiles(appContext).firstOrNull()
        val latestCrash = latestFile
            ?.let { file -> runCatching { file.readText(Charsets.UTF_8) }.getOrNull() }
        val logPathHint = latestFile?.let { resolveDisplayLogPath(appContext, it.name) }
        return formatDiagnosticBundle(
            envHeader = buildEnvironmentHeader(appContext, appContext.packageName),
            breadcrumbs = snapshotBreadcrumbs(),
            latestCrash = latestCrash,
            latestCrashPath = logPathHint,
        )
    }

    internal fun formatDiagnosticBundle(
        envHeader: String,
        breadcrumbs: List<String>,
        latestCrash: String?,
        latestCrashPath: String? = null,
    ): String = buildString {
        append("=== Eta Flat Diagnostic Bundle ===\n")
        append(envHeader)
        if (!latestCrash.isNullOrBlank()) {
            append("\n=== Latest Crash Report ===\n")
            if (!latestCrashPath.isNullOrBlank()) {
                append("LogPath: ").append(latestCrashPath).append('\n')
            }
            append(latestCrash.take(12_000))
            if (latestCrash.length > 12_000) append("\n...(truncated)\n")
        } else {
            append("\n=== Latest Crash Report ===\n(none)\n")
        }
        append("\n--- Breadcrumbs (").append(breadcrumbs.size).append(") ---\n")
        if (breadcrumbs.isEmpty()) {
            append("(empty)\n")
        } else {
            breadcrumbs.forEach { append(it).append('\n') }
        }
    }

    fun createShareDiagnosticIntent(context: Context, customText: String? = null): Intent? {
        val appContext = context.applicationContext
        return runCatching {
            val dir = File(appContext.cacheDir, DIAGNOSTIC_DIR).apply { mkdirs() }
            dir.listFiles()?.forEach { old ->
                if (System.currentTimeMillis() - old.lastModified() > 24 * 3600_000L) old.delete()
            }
            val file = File(dir, "eta-flat-diagnostic-${System.currentTimeMillis()}.txt")
            file.writeText(customText ?: buildDiagnosticBundleText(appContext), Charsets.UTF_8)
            val uri = FileProvider.getUriForFile(
                appContext,
                "${appContext.packageName}.fileprovider",
                file,
            )
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "Eta Flat Diagnostic Report")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }.getOrNull()
    }

    private fun persistJavaCrash(
        appContext: Context,
        processName: String,
        thread: Thread,
        throwable: Throwable,
    ): File? {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val nowMs = System.currentTimeMillis()
        val text = buildString {
            append(buildEnvironmentHeader(appContext, processName))
            append("Thread: ").append(thread.name)
        @Suppress("DEPRECATION")
        append(" (id=").append(thread.id).append(")\n")
            append("Time: ").append(formatTime(nowMs)).append('\n')
            append("Exception: ").append(throwable::class.java.name)
            throwable.message?.let { append(": ").append(sanitizeSensitiveText(it)) }
            append("\n\n--- Stacktrace ---\n")
            append(sw.toString())
            append('\n')
            appendBreadcrumbsSection(this)
        }
        val file = writeReportFile(appContext, "crash_$nowMs.txt", text)
        if (file != null) {
            appContext.getSharedPreferences(CRASH_GUARD_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_UNREAD_CRASH_FILE, file.name)
                .commit()
        }
        return file
    }

    private fun tryLaunchCrashFeedback(
        appContext: Context,
        reportFile: File,
        displayPath: String,
        headline: String,
    ): Boolean {
        val prefs = appContext.getSharedPreferences(CRASH_GUARD_PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val lastAt = prefs.getLong(KEY_LAST_CRASH_UI_AT, 0L)
        if (now - lastAt in 0..CRASH_GUARD_COOLDOWN_MS) {
            return false
        }
        prefs.edit().putLong(KEY_LAST_CRASH_UI_AT, now).commit()

        val overlayStarted = if (Settings.canDrawOverlays(appContext)) {
            runCatching {
                val serviceClass = Class.forName("io.github.mangi.eta.ui.screens.crash.CrashOverlayService")
                val overlayIntent = Intent(appContext, serviceClass).apply {
                    putExtra(EXTRA_REPORT_FILE_NAME, reportFile.name)
                    putExtra(EXTRA_ERROR_HEADLINE, headline)
                    putExtra(EXTRA_LOG_PATH, displayPath)
                }
                appContext.startService(overlayIntent) != null
            }.getOrDefault(false)
        } else {
            false
        }

        val activityStarted = runCatching {
            val clazz = Class.forName("io.github.mangi.eta.ui.screens.crash.CrashReportActivity")
            val intent = Intent(appContext, clazz).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                putExtra(EXTRA_REPORT_FILE_NAME, reportFile.name)
                putExtra(EXTRA_ERROR_HEADLINE, headline)
                putExtra(EXTRA_LOG_PATH, displayPath)
            }
            appContext.startActivity(intent)
            true
        }.getOrDefault(false)

        return overlayStarted || activityStarted
    }

    private fun postCrashNotification(
        appContext: Context,
        reportFile: File,
        displayPath: String,
        headline: String,
    ) {
        runCatching {
            val nm = appContext.getSystemService(NotificationManager::class.java) ?: return
            if (!nm.areNotificationsEnabled()) return
            val channel = NotificationChannel(
                CRASH_CHANNEL_ID,
                AppStrings.get(R.string.crash_notification_channel_name, "崩溃诊断提醒"),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = AppStrings.get(R.string.crash_notification_channel_desc, "应用发生意外退出时显示本地日志路径并打开诊断页")
            }
            nm.createNotificationChannel(channel)

            val clazz = Class.forName("io.github.mangi.eta.ui.screens.crash.CrashReportActivity")
            val tapIntent = Intent(appContext, clazz).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                putExtra(EXTRA_REPORT_FILE_NAME, reportFile.name)
                putExtra(EXTRA_ERROR_HEADLINE, headline)
                putExtra(EXTRA_LOG_PATH, displayPath)
            }
            val pendingIntent = PendingIntent.getActivity(
                appContext,
                CRASH_NOTIFICATION_ID,
                tapIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val title = AppStrings.get(R.string.crash_notification_title, "Eta Flat 刚才意外退出了")
            val body = AppStrings.get(
                R.string.crash_notification_body,
                "%1\$s\n日志已保存至：%2\$s",
                headline,
                displayPath,
            )
            val notification = Notification.Builder(appContext, CRASH_CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(title)
                .setContentText(headline)
                .setStyle(Notification.BigTextStyle().bigText(body))
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_ERROR)
                .build()
            nm.notify(CRASH_NOTIFICATION_ID, notification)
        }
    }

    fun resolveDisplayLogPath(context: Context, fileName: String): String {
        val appContext = context.applicationContext
        val cleanName = if (fileName.isNotBlank()) File(fileName).name else ""
        val extDir = externalCrashDir(appContext)
        if (extDir != null) {
            return if (cleanName.isNotEmpty()) File(extDir, cleanName).absolutePath else extDir.absolutePath
        }
        val internalDir = crashDir(appContext)
        return if (cleanName.isNotEmpty()) File(internalDir, cleanName).absolutePath else internalDir.absolutePath
    }

    private fun buildEnvironmentHeader(context: Context, processName: String): String = buildString {
        append("App: Eta Flat ").append(BuildConfig.VERSION_NAME)
            .append(" (").append(BuildConfig.VERSION_CODE).append(")\n")
        append("Package: ").append(context.packageName).append('\n')
        append("Process: ").append(processName).append('\n')
        append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
            .append(" (").append(Build.DEVICE).append(")\n")
        append("Android: ").append(Build.VERSION.RELEASE)
            .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
        append("Build: ").append(Build.DISPLAY).append('\n')
    }

    private fun appendBreadcrumbsSection(out: StringBuilder) {
        val items = snapshotBreadcrumbs()
        out.append("\n--- Breadcrumbs (").append(items.size).append(") ---\n")
        if (items.isEmpty()) {
            out.append("(empty)\n")
        } else {
            items.forEach { out.append(it).append('\n') }
        }
    }

    private fun crashDir(context: Context): File =
        File(context.filesDir, CRASH_DIR).apply { mkdirs() }

    private fun externalCrashDir(context: Context): File? =
        runCatching {
            context.getExternalFilesDir(CRASH_DIR)?.apply { mkdirs() }
        }.getOrNull()

    private fun listReportFiles(context: Context): List<File> =
        crashDir(context)
            .listFiles { f -> f.isFile && f.name.endsWith(".txt") }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()

    private fun writeReportFile(context: Context, name: String, content: String): File? {
        runCatching {
            val extDir = externalCrashDir(context)
            if (extDir != null) {
                val extTarget = File(extDir, name)
                extTarget.writeText(content, Charsets.UTF_8)
                val extAll = extDir.listFiles { f -> f.isFile && f.name.endsWith(".txt") }
                    ?.sortedByDescending { it.lastModified() }
                    .orEmpty()
                if (extAll.size > MAX_REPORT_FILES) {
                    extAll.drop(MAX_REPORT_FILES).forEach { it.delete() }
                }
            }
        }
        return runCatching {
            val dir = crashDir(context)
            val target = File(dir, name)
            target.writeText(content, Charsets.UTF_8)
            val all = listReportFiles(context)
            if (all.size > MAX_REPORT_FILES) {
                all.drop(MAX_REPORT_FILES).forEach { it.delete() }
            }
            target
        }.getOrNull()
    }

    private fun isUnexpectedExitReason(reason: Int): Boolean =
        reason == ApplicationExitInfo.REASON_CRASH ||
            reason == ApplicationExitInfo.REASON_CRASH_NATIVE ||
            reason == ApplicationExitInfo.REASON_ANR ||
            reason == ApplicationExitInfo.REASON_LOW_MEMORY

    private fun exitReasonLabel(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "NATIVE_CRASH"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        else -> "EXIT_$reason"
    }

    private fun formatTime(ms: Long): String =
        timestampFormat.get()?.format(Date(ms)) ?: ms.toString()

    internal const val EXTRA_REPORT_FILE_NAME = "extra_report_file_name"
    internal const val EXTRA_ERROR_HEADLINE = "extra_error_headline"
    internal const val EXTRA_LOG_PATH = "extra_log_path"

    private val BEARER_REGEX = Regex("""Bearer\s+[A-Za-z0-9._\-+/=]+""", RegexOption.IGNORE_CASE)
    private val KEY_PREFIX_REGEX = Regex("""\b(?:sk-[A-Za-z0-9_-]{8,}|AIza[A-Za-z0-9_-]{12,}|gh[po]_[A-Za-z0-9]{12,})""")
    private val AUTH_HEADER_REGEX = Regex("""(?i)\b(Cookie|Authorization|x-api-key)\s*[:=]\s*[^\r\n;]+""")
    private val SECRET_KV_REGEX = Regex("""(?i)\b(pwd|password|token|secret|api_?key)\s*[:=]\s*[^\s,&;]+""")
}

internal data class CrashReportSummary(
    val fileName: String,
    val headline: String,
    val reportText: String,
    val createdAtMs: Long,
    val displayPath: String = "",
)
