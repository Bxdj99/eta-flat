package io.github.mangi.eta.ui.markdown.rich

import android.annotation.SuppressLint
import android.graphics.Color as AndroidColor
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Schema
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.mangi.eta.R
import io.github.mangi.eta.ui.components.EtaMonospace
import io.github.mangi.eta.ui.components.chat.shell.FlatCircleIconButton
import io.github.mangi.eta.ui.components.chat.shell.rememberFlatChatPalette
import java.io.ByteArrayInputStream
import kotlinx.coroutines.delay
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 独立 Window 的 Mermaid 全屏预览弹窗：
 * - 完全脱离主窗口与任何 `layerBackdrop` / `blur` 采样树，从根源避免 Vulkan SIGTRAP 闪退；
 * - 强制 `blockNetworkLoads = true` 仅从本地 `assets/mermaid/` 加载离线引擎；
 * - 支持双指缩放、明暗主题同步及图形/源码视图切换。
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun MermaidFullscreenDialog(
    spec: MermaidBlockSpec,
    isDark: Boolean,
    onDismiss: () -> Unit,
) {
    val palette = rememberFlatChatPalette()
    var showSource by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }
    var pageLoaded by remember { mutableStateOf(false) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current

    LaunchedEffect(copied) {
        if (copied) {
            delay(1_400L)
            copied = false
        }
    }

    LaunchedEffect(pageLoaded, spec.code, isDark, webViewRef) {
        val view = webViewRef ?: return@LaunchedEffect
        if (pageLoaded) {
            val js = "window.renderMermaid(${JSONObject.quote(spec.code)}, $isDark);"
            view.evaluateJavascript(js, null)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            webViewRef?.apply {
                stopLoading()
                loadUrl("about:blank")
                removeAllViews()
                destroy()
            }
            webViewRef = null
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(palette.pageBackground)
                .windowInsetsPadding(WindowInsets.statusBars)
                .windowInsetsPadding(WindowInsets.navigationBars),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FlatCircleIconButton(
                    onClick = onDismiss,
                    size = 38.dp,
                    contentDescription = stringResource(R.string.rich_mermaid_close),
                    palette = palette,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = null,
                        modifier = Modifier.size(19.dp),
                        tint = palette.textPrimary,
                    )
                }

                Spacer(modifier = Modifier.width(12.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = spec.title ?: stringResource(R.string.rich_mermaid_preview_title),
                        style = MiuixTheme.textStyles.body1.copy(
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = palette.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = spec.kind.displayLabel(),
                        style = MiuixTheme.textStyles.footnote2.copy(fontSize = 12.sp),
                        color = palette.textSecondary,
                        maxLines = 1,
                    )
                }

                IconButton(
                    onClick = { showSource = !showSource },
                    minWidth = 36.dp,
                    minHeight = 36.dp,
                ) {
                    Icon(
                        imageVector = if (showSource) Icons.Rounded.Schema else Icons.Rounded.Code,
                        contentDescription = stringResource(
                            if (showSource) R.string.rich_mermaid_view_diagram else R.string.rich_mermaid_view_source,
                        ),
                        modifier = Modifier.size(18.dp),
                        tint = palette.textPrimary,
                    )
                }

                IconButton(
                    onClick = {
                        @Suppress("DEPRECATION")
                        clipboard.setText(AnnotatedString(spec.code))
                        copied = true
                    },
                    minWidth = 36.dp,
                    minHeight = 36.dp,
                ) {
                    Icon(
                        imageVector = if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                        contentDescription = stringResource(
                            if (copied) R.string.copy_copied else R.string.copy_code,
                        ),
                        modifier = Modifier.size(17.dp),
                        tint = if (copied) MiuixTheme.colorScheme.primary else palette.textPrimary,
                    )
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(0.5.dp)
                    .background(palette.borderSubtle),
            )

            Box(modifier = Modifier.fillMaxSize()) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { context ->
                        WebView(context).apply {
                            setBackgroundColor(
                                if (isDark) AndroidColor.parseColor("#121212") else AndroidColor.WHITE,
                            )
                            settings.apply {
                                javaScriptEnabled = true
                                domStorageEnabled = false
                                allowFileAccess = true
                                @Suppress("DEPRECATION")
                                allowFileAccessFromFileURLs = true
                                @Suppress("DEPRECATION")
                                allowUniversalAccessFromFileURLs = false
                                blockNetworkLoads = true
                                loadsImagesAutomatically = false
                                builtInZoomControls = true
                                displayZoomControls = false
                                useWideViewPort = true
                                loadWithOverviewMode = true
                                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            }
                            webViewClient = object : WebViewClient() {
                                override fun shouldInterceptRequest(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                ): WebResourceResponse? {
                                    val url = request?.url?.toString().orEmpty()
                                    if (url.startsWith("file:///android_asset/mermaid/")) {
                                        return null
                                    }
                                    return WebResourceResponse(
                                        "text/plain",
                                        "UTF-8",
                                        ByteArrayInputStream(ByteArray(0)),
                                    )
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    pageLoaded = true
                                }
                            }
                            webViewRef = this
                            loadUrl("file:///android_asset/mermaid/mermaid_preview.html")
                        }
                    },
                    update = { view ->
                        view.setBackgroundColor(
                            if (isDark) AndroidColor.parseColor("#121212") else AndroidColor.WHITE,
                        )
                    },
                )
                if (showSource) {
                    val codePalette = rememberCodeHighlightPalette(isDark)
                    val highlighted = remember(spec.code, codePalette) {
                        CodeSyntaxHighlighter.highlight(spec.code, "mermaid", codePalette)
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(palette.pageBackground)
                            .verticalScroll(rememberScrollState())
                            .horizontalScroll(rememberScrollState())
                            .padding(16.dp),
                    ) {
                        Text(
                            text = highlighted,
                            style = MiuixTheme.textStyles.body2.copy(
                                fontFamily = EtaMonospace,
                                fontSize = 13.sp,
                                lineHeight = 20.sp,
                            ),
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun MermaidDiagramKind.displayLabel(): String = when (this) {
    MermaidDiagramKind.Flowchart -> stringResource(R.string.rich_mermaid_kind_flowchart)
    MermaidDiagramKind.Sequence -> stringResource(R.string.rich_mermaid_kind_sequence)
    MermaidDiagramKind.ClassDiagram -> stringResource(R.string.rich_mermaid_kind_class)
    MermaidDiagramKind.StateDiagram -> stringResource(R.string.rich_mermaid_kind_state)
    MermaidDiagramKind.ErDiagram -> stringResource(R.string.rich_mermaid_kind_er)
    MermaidDiagramKind.Gantt -> stringResource(R.string.rich_mermaid_kind_gantt)
    MermaidDiagramKind.Pie -> stringResource(R.string.rich_mermaid_kind_pie)
    MermaidDiagramKind.Mindmap -> stringResource(R.string.rich_mermaid_kind_mindmap)
    MermaidDiagramKind.Unknown -> stringResource(R.string.rich_mermaid_kind_generic)
}
