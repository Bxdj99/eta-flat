package io.github.mangi.eta.ui.screens.browser

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.webkit.CookieManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.lifecycle.lifecycleScope
import io.github.mangi.eta.agent.browser.BrowserSessionRegistry
import io.github.mangi.eta.data.repository.AppearanceSettingsRepository
import io.github.mangi.eta.ui.app.AgentAppTheme
import kotlinx.coroutines.launch

/** WebView 保持在固定窗口内，进出动画由系统合成窗口，避免整页绘制裁剪介入网页渲染。 */
class AgentBrowserActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val sessionKey = intent.getStringExtra(EXTRA_SESSION_KEY)?.takeIf { it.isNotBlank() }
        if (sessionKey == null) {
            finish()
            return
        }
        val initialUrl = intent.getStringExtra(EXTRA_INITIAL_URL)?.trim()?.takeIf { it.isNotEmpty() }
        val initialDesktopMode = intent.getBooleanExtra(EXTRA_DESKTOP_MODE, false)
        enableEdgeToEdge()
        val session = BrowserSessionRegistry.get(sessionKey)
        lifecycleScope.launch {
            val initialAppearance = AppearanceSettingsRepository.settings()
            setContent {
                val appearance by AppearanceSettingsRepository.settingsFlow().collectAsStateWithLifecycle(initialValue = initialAppearance)
                AgentAppTheme(
                    appearance = appearance,
                    provideGlassHost = true,
                    // 浏览器窗口内嵌硬件加速 WebView，动态挂载/卸载根级 layerBackdrop 离屏录制会引发网页闪烁；
                    // 保留 TopLayer 与弹窗宿主，菜单与对话框使用 Miuix 实色容器 + 描边阴影回退。
                    captureSceneBackdrop = false,
                    onResolvedDarkModeChange = { isDark ->
                        val style = if (isDark) {
                            SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                        } else {
                            SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
                        }
                        enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
                    },
                ) {
                    AgentBrowserScreen(
                        session = session,
                        onBack = ::finish,
                        initialUrl = initialUrl,
                        initialDesktopMode = initialDesktopMode,
                    )
                }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        runCatching { CookieManager.getInstance().flush() }
    }

    override fun onStop() {
        super.onStop()
        runCatching { CookieManager.getInstance().flush() }
    }

    companion object {
        private const val EXTRA_SESSION_KEY = "io.github.mangi.eta.extra.BROWSER_SESSION_KEY"
        private const val EXTRA_INITIAL_URL = "io.github.mangi.eta.extra.INITIAL_URL"
        private const val EXTRA_DESKTOP_MODE = "io.github.mangi.eta.extra.DESKTOP_MODE"

        fun createIntent(context: Context, sessionKey: String): Intent {
            require(sessionKey.isNotBlank())
            return Intent(context, AgentBrowserActivity::class.java).putExtra(EXTRA_SESSION_KEY, sessionKey)
        }

        fun createLoginIntent(
            context: Context,
            sessionKey: String,
            initialUrl: String,
            desktopMode: Boolean = false,
        ): Intent {
            require(sessionKey.isNotBlank())
            require(initialUrl.isNotBlank())
            return createIntent(context, sessionKey)
                .putExtra(EXTRA_INITIAL_URL, initialUrl)
                .putExtra(EXTRA_DESKTOP_MODE, desktopMode)
        }
    }
}
