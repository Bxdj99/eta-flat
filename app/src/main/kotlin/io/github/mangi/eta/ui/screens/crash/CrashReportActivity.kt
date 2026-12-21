package io.github.mangi.eta.ui.screens.crash

import android.app.Activity
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.github.mangi.eta.R
import io.github.mangi.eta.core.CrashReportStore
import io.github.mangi.eta.ui.MainActivity
import java.io.File

/**
 * 独立 `:crash` 进程的纯原生崩溃自救页（零 Compose / AppContainer 依赖）。
 */
class CrashReportActivity : Activity() {

    private var reportText: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runCatching {
            getSystemService(NotificationManager::class.java)
                ?.cancel(CrashReportStore.CRASH_NOTIFICATION_ID)
        }
        val fileName = intent.getStringExtra(CrashReportStore.EXTRA_REPORT_FILE_NAME).orEmpty()
        val headline = intent.getStringExtra(CrashReportStore.EXTRA_ERROR_HEADLINE).orEmpty()
        val logPath = intent.getStringExtra(CrashReportStore.EXTRA_LOG_PATH)
            ?.takeIf { it.isNotBlank() }
            ?: CrashReportStore.resolveDisplayLogPath(this, fileName)
        reportText = loadReportText(fileName, headline)

        val isDark = (resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES

        val bgColor = if (isDark) Color.parseColor("#0E0F12") else Color.parseColor("#F6F7F9")
        val cardColor = if (isDark) Color.parseColor("#181A20") else Color.WHITE
        val textPrimary = if (isDark) Color.parseColor("#F3F4F6") else Color.parseColor("#111827")
        val textSecondary = if (isDark) Color.parseColor("#9CA3AF") else Color.parseColor("#6B7280")
        val accentColor = Color.parseColor("#2563EB")
        val secondaryBtnBg = if (isDark) Color.parseColor("#252830") else Color.parseColor("#EBEEF3")

        val dp: (Int) -> Int = { value ->
            TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                value.toFloat(),
                resources.displayMetrics,
            ).toInt()
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgColor)
            setPadding(dp(20), dp(48), dp(20), dp(28))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        val titleView = TextView(this).apply {
            text = getString(R.string.crash_page_title)
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setTypeface(typeface, Typeface.BOLD)
        }
        val subtitleView = TextView(this).apply {
            text = getString(R.string.crash_page_subtitle)
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, dp(8), 0, dp(10))
        }

        val pathBanner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(cardColor)
                cornerRadius = dp(12).toFloat()
            }
            setPadding(dp(14), dp(10), dp(14), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
            setOnClickListener {
                val cm = getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(ClipData.newPlainText("Eta Flat Crash Log Path", logPath))
                Toast.makeText(this@CrashReportActivity, getString(R.string.crash_path_copied_toast), Toast.LENGTH_SHORT).show()
            }
        }
        val pathLabelView = TextView(this).apply {
            text = getString(R.string.crash_log_path_label)
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(typeface, Typeface.BOLD)
        }
        val pathValueView = TextView(this).apply {
            text = logPath
            setTextColor(accentColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.MIDDLE
            setPadding(0, dp(2), 0, 0)
        }
        pathBanner.addView(pathLabelView)
        pathBanner.addView(pathValueView)

        val summaryCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(cardColor)
                cornerRadius = dp(16).toFloat()
            }
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        val headlineView = TextView(this).apply {
            text = headline.ifBlank { getString(R.string.crash_page_default_headline) }
            setTextColor(Color.parseColor("#DC2626"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(0, 0, 0, dp(10))
        }
        val detailScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        val detailText = TextView(this).apply {
            text = reportText.take(6_000)
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        detailScroll.addView(detailText)
        summaryCard.addView(headlineView)
        summaryCard.addView(detailScroll)

        fun makeButton(label: String, bg: Int, fg: Int, onClick: () -> Unit): TextView =
            TextView(this).apply {
                text = label
                setTextColor(fg)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(13), dp(16), dp(13))
                background = GradientDrawable().apply {
                    setColor(bg)
                    cornerRadius = dp(12).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(10) }
                setOnClickListener { onClick() }
            }

        val askEtaBtn = makeButton(
            label = getString(R.string.crash_action_ask_eta),
            bg = accentColor,
            fg = Color.WHITE,
        ) {
            CrashReportStore.markUnreadCrashHandled(this)
            val safeReport = CrashReportStore.sanitizeSensitiveText(reportText).take(3_200)
            val cm = getSystemService(ClipboardManager::class.java)
            cm?.setPrimaryClip(ClipData.newPlainText("Eta Flat Crash Report", safeReport))
            val analyzeIntent = Intent(this, MainActivity::class.java).apply {
                action = Intent.ACTION_SEND
                type = "text/plain"
                putExtra(
                    Intent.EXTRA_TEXT,
                    "\$eta-flat-doctor 请帮我分析以下刚刚发生的 Eta Flat 崩溃日志并给出排查建议：\n\n```\n$safeReport\n```",
                )
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }
            startActivity(analyzeIntent)
            finish()
        }

        val copyBtn = makeButton(
            label = getString(R.string.crash_action_copy),
            bg = secondaryBtnBg,
            fg = textPrimary,
        ) {
            val cm = getSystemService(ClipboardManager::class.java)
            cm?.setPrimaryClip(ClipData.newPlainText("Eta Flat Crash Report", reportText))
            Toast.makeText(this, getString(R.string.crash_copied_toast), Toast.LENGTH_SHORT).show()
        }

        val shareBtn = makeButton(
            label = getString(R.string.crash_action_share),
            bg = secondaryBtnBg,
            fg = textPrimary,
        ) {
            val intent = CrashReportStore.createShareDiagnosticIntent(this, reportText)
            if (intent != null) {
                runCatching { startActivity(Intent.createChooser(intent, getString(R.string.crash_action_share))) }
                    .onFailure {
                        Toast.makeText(this, getString(R.string.crash_share_failed), Toast.LENGTH_SHORT).show()
                    }
            } else {
                Toast.makeText(this, getString(R.string.crash_share_failed), Toast.LENGTH_SHORT).show()
            }
        }

        val restartBtn = makeButton(
            label = getString(R.string.crash_action_restart),
            bg = secondaryBtnBg,
            fg = textPrimary,
        ) {
            CrashReportStore.markUnreadCrashHandled(this)
            val restart = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }
            startActivity(restart)
            finish()
        }

        root.addView(titleView)
        root.addView(subtitleView)
        root.addView(pathBanner)
        root.addView(
            summaryCard,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ).apply { bottomMargin = dp(6) },
        )
        root.addView(askEtaBtn)
        root.addView(copyBtn)
        root.addView(shareBtn)
        root.addView(restartBtn)
        setContentView(root)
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
