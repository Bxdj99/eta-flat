package io.github.mangi.eta.ui.screens.crash

import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.IBinder
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.github.mangi.eta.R
import io.github.mangi.eta.core.CrashReportStore
import java.io.File

/**
 * 独立 `:crash` 进程的崩溃浮窗服务（零 Compose / AppContainer 依赖）。
 *
 * 当用户已开启悬浮窗权限且冷启动秒退被系统后台启动拦截时，仍能立即弹出浮窗展示异常摘要与本地日志路径。
 */
class CrashOverlayService : Service() {

    private var windowManager: WindowManager? = null
    private var overlayView: View? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        val fileName = intent?.getStringExtra(CrashReportStore.EXTRA_REPORT_FILE_NAME).orEmpty()
        val headline = intent?.getStringExtra(CrashReportStore.EXTRA_ERROR_HEADLINE).orEmpty()
        val logPath = intent?.getStringExtra(CrashReportStore.EXTRA_LOG_PATH)
            ?.takeIf { it.isNotBlank() }
            ?: CrashReportStore.resolveDisplayLogPath(this, fileName)
        val reportText = loadReportText(fileName, headline)

        showOverlay(
            fileName = fileName,
            headline = headline,
            logPath = logPath,
            reportText = reportText,
        )
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        removeExistingOverlay()
        super.onDestroy()
    }

    private fun showOverlay(
        fileName: String,
        headline: String,
        logPath: String,
        reportText: String,
    ) {
        val wm = getSystemService(WindowManager::class.java) ?: run {
            stopSelf()
            return
        }
        removeExistingOverlay()

        val isDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val cardBg = if (isDark) Color.parseColor("#181A20") else Color.WHITE
        val innerBg = if (isDark) Color.parseColor("#232630") else Color.parseColor("#F3F4F6")
        val textPrimary = if (isDark) Color.parseColor("#F3F4F6") else Color.parseColor("#111827")
        val textSecondary = if (isDark) Color.parseColor("#9CA3AF") else Color.parseColor("#4B5563")
        val accentColor = Color.parseColor("#2563EB")
        val dangerColor = Color.parseColor("#DC2626")

        val dp: (Int) -> Int = { value ->
            TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                value.toFloat(),
                resources.displayMetrics,
            ).toInt()
        }

        val dm = resources.displayMetrics
        val cardWidth = (dm.widthPixels * 0.92f).toInt().coerceAtLeast(dp(280))
        val maxStackHeight = (dm.heightPixels * 0.30f).toInt().coerceAtLeast(dp(120))

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(14))
            background = GradientDrawable().apply {
                setColor(cardBg)
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), if (isDark) Color.parseColor("#323644") else Color.parseColor("#E5E7EB"))
            }
            elevation = dp(12).toFloat()
        }

        val titleView = TextView(this).apply {
            text = getString(R.string.crash_overlay_title)
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTypeface(typeface, Typeface.BOLD)
        }

        val headlineView = TextView(this).apply {
            text = headline.ifBlank { getString(R.string.crash_page_default_headline) }
            setTextColor(dangerColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(0, dp(6), 0, dp(8))
        }

        val pathBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                setColor(innerBg)
                cornerRadius = dp(10).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
        }
        val pathLabel = TextView(this).apply {
            text = getString(R.string.crash_log_path_label)
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(typeface, Typeface.BOLD)
        }
        val pathText = TextView(this).apply {
            text = logPath
            setTextColor(accentColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.MIDDLE
            setPadding(0, dp(2), 0, 0)
        }
        pathBox.addView(pathLabel)
        pathBox.addView(pathText)
        pathBox.setOnClickListener {
            copyText("Eta Flat Crash Log Path", logPath, getString(R.string.crash_path_copied_toast))
        }

        val stackScroll = ScrollView(this).apply {
            background = GradientDrawable().apply {
                setColor(innerBg)
                cornerRadius = dp(10).toFloat()
            }
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                maxStackHeight,
            ).apply { bottomMargin = dp(10) }
        }
        val stackText = TextView(this).apply {
            text = reportText.take(2_500)
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
        }
        stackScroll.addView(stackText)

        fun makeActionBtn(label: String, bg: Int, fg: Int, weight: Float, onClick: () -> Unit): TextView =
            TextView(this).apply {
                text = label
                setTextColor(fg)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(8), dp(10), dp(8), dp(10))
                background = GradientDrawable().apply {
                    setColor(bg)
                    cornerRadius = dp(10).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    weight,
                )
                setOnClickListener { onClick() }
            }

        val actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }

        val copyBtn = makeActionBtn(
            label = getString(R.string.crash_overlay_copy_log),
            bg = accentColor,
            fg = Color.WHITE,
            weight = 1.2f,
        ) {
            copyText("Eta Flat Crash Report", reportText, getString(R.string.crash_copied_toast))
        }
        val detailBtn = makeActionBtn(
            label = getString(R.string.crash_overlay_open_detail),
            bg = innerBg,
            fg = textPrimary,
            weight = 1f,
        ) {
            val activityIntent = Intent(this, CrashReportActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                putExtra(CrashReportStore.EXTRA_REPORT_FILE_NAME, fileName)
                putExtra(CrashReportStore.EXTRA_ERROR_HEADLINE, headline)
                putExtra(CrashReportStore.EXTRA_LOG_PATH, logPath)
            }
            runCatching { startActivity(activityIntent) }
            stopSelf()
        }
        val closeBtn = makeActionBtn(
            label = getString(R.string.crash_overlay_close),
            bg = innerBg,
            fg = textSecondary,
            weight = 0.75f,
        ) {
            stopSelf()
        }

        (detailBtn.layoutParams as LinearLayout.LayoutParams).marginStart = dp(6)
        (closeBtn.layoutParams as LinearLayout.LayoutParams).marginStart = dp(6)
        actionsRow.addView(copyBtn)
        actionsRow.addView(detailBtn)
        actionsRow.addView(closeBtn)

        card.addView(titleView)
        card.addView(headlineView)
        card.addView(pathBox)
        card.addView(stackScroll)
        card.addView(actionsRow)

        val params = WindowManager.LayoutParams(
            cardWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.CENTER
            title = "EtaFlatCrashOverlay"
        }

        val added = runCatching {
            wm.addView(card, params)
            true
        }.getOrDefault(false)
        if (added) {
            windowManager = wm
            overlayView = card
        } else {
            stopSelf()
        }
    }

    private fun removeExistingOverlay() {
        val wm = windowManager ?: return
        val view = overlayView ?: return
        runCatching { wm.removeViewImmediate(view) }
        overlayView = null
        windowManager = null
    }

    private fun copyText(label: String, text: String, toastMessage: String) {
        getSystemService(ClipboardManager::class.java)
            ?.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(applicationContext, toastMessage, Toast.LENGTH_SHORT).show()
    }

    private fun loadReportText(fileName: String, headline: String): String {
        if (fileName.isNotBlank()) {
            val dir = File(filesDir, "crash_reports")
            val target = File(dir, File(fileName).name)
            val text = runCatching { target.readText(Charsets.UTF_8) }.getOrNull()
            if (!text.isNullOrBlank()) return text
        }
        return CrashReportStore.buildDiagnosticBundleText(this).let { bundle ->
            if (headline.isNotBlank()) "Headline: $headline\n\n$bundle" else bundle
        }
    }
}
