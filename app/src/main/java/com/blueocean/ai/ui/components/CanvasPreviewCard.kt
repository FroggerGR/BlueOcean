package com.blueocean.ai.ui.components

import android.annotation.SuppressLint
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.blueocean.ai.agent.SwarmWorkerState
import com.blueocean.ai.data.AgentTaskStatus
import com.blueocean.ai.engine.CanvasPayload
import com.blueocean.ai.engine.CanvasPreviewEngine
import com.blueocean.ai.ui.theme.BlueOceanColors
import java.io.ByteArrayInputStream

@Composable
fun SwarmWorkerStrip(
    workers: List<SwarmWorkerState>,
    modifier: Modifier = Modifier
) {
    if (workers.isEmpty()) return
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        for (w in workers) {
            val dotColor = when (w.status) {
                AgentTaskStatus.VERIFIED -> Color(0xFF38BDF8)
                AgentTaskStatus.RUNNING -> Color(0xFF7DD3FC)
                AgentTaskStatus.DENIED -> Color(0xFFF87171)
                else -> Color(0xFF64748B)
            }
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xCC07152B))
                    .border(1.dp, dotColor.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(dotColor)
                )
                Spacer(Modifier.width(6.dp))
                Column {
                    Text(
                        text = w.title,
                        color = BlueOceanColors.TextPrimary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (w.summary.isNotBlank()) {
                        Text(
                            text = w.summary,
                            color = BlueOceanColors.TextSecondary,
                            fontSize = 9.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun CanvasPreviewCard(
    payload: CanvasPayload,
    onExportHtml: (CanvasPayload) -> Unit,
    modifier: Modifier = Modifier,
    previewHeight: Dp = 320.dp,
    onRetryCanvas: (() -> Unit)? = null
) {
    var showFullscreen by remember(payload.id) { mutableStateOf(false) }
    var showCode by remember(payload.id) { mutableStateOf(false) }
    var reloadNonce by remember(payload.id) { mutableIntStateOf(0) }
    var runtimeError by remember(payload.id) { mutableStateOf<String?>(null) }

    val activeError = runtimeError ?: payload.defectMessage

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(Color(0xFF040B18))
            .border(
                1.dp,
                if (activeError != null) Color(0x99F87171) else BlueOceanColors.SpecularCyanRim,
                RoundedCornerShape(18.dp)
            )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF07142A))
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = payload.title,
                    color = BlueOceanColors.TextPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = payload.kind.label + when {
                        !payload.hasRenderableMarkup -> " · Build Defect"
                        activeError != null -> " · Runtime Error"
                        else -> " · Interactive Preview"
                    },
                    color = if (activeError != null) Color(0xFFFCA5A5) else BlueOceanColors.StarlightCyan.copy(alpha = 0.85f),
                    fontSize = 10.5.sp,
                    maxLines = 1
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                CanvasActionChip(if (showCode) "Preview" else "Code") { showCode = !showCode }
                if (onRetryCanvas != null && activeError != null) {
                    CanvasActionChip("Retry") {
                        runtimeError = null
                        onRetryCanvas()
                    }
                }
                CanvasActionChip("Reload") {
                    runtimeError = null
                    reloadNonce++
                }
                if (payload.hasRenderableMarkup) {
                    CanvasActionChip("Expand") { showFullscreen = true }
                }
                CanvasActionChip("Save") { onExportHtml(payload) }
            }
        }

        if (activeError != null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xCC450A0A))
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text(
                    text = activeError,
                    color = Color(0xFFFECACA),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        if (showCode || !payload.hasRenderableMarkup) {
            val clipboard = LocalClipboardManager.current
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(previewHeight)
                    .background(Color(0xFF030812))
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .horizontalScroll(rememberScrollState())
                        .padding(12.dp)
                ) {
                    Text(
                        text = payload.html,
                        color = Color(0xFFBAE6FD),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.5.sp,
                        lineHeight = 14.sp
                    )
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                ) {
                    CanvasActionChip("Copy Code") {
                        clipboard.setText(AnnotatedString(payload.html))
                    }
                }
            }
        } else if (!showFullscreen) {
            SandboxedCanvasWebView(
                html = payload.html,
                reloadNonce = reloadNonce,
                onJsError = { msg -> runtimeError = msg },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(previewHeight)
            )
        } else {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(previewHeight)
                    .background(Color(0xFF040B18)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "Viewing in fullscreen…",
                    color = BlueOceanColors.TextMuted,
                    fontSize = 12.sp
                )
            }
        }
    }

    if (showFullscreen && payload.hasRenderableMarkup) {
        Dialog(
            onDismissRequest = { showFullscreen = false },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xFF040B18))
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF07142A))
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = payload.title,
                        color = BlueOceanColors.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    val clipboard = LocalClipboardManager.current
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        CanvasActionChip(if (showCode) "Preview" else "Code") { showCode = !showCode }
                        CanvasActionChip("Copy") { clipboard.setText(AnnotatedString(payload.html)) }
                        if (onRetryCanvas != null && activeError != null) {
                            CanvasActionChip("Retry") {
                                runtimeError = null
                                onRetryCanvas()
                            }
                        }
                        CanvasActionChip("Reload") {
                            runtimeError = null
                            reloadNonce++
                        }
                        CanvasActionChip("Save") { onExportHtml(payload) }
                        CanvasActionChip("Close") { showFullscreen = false }
                    }
                }
                if (activeError != null) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xCC450A0A))
                            .padding(horizontal = 14.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = activeError,
                            color = Color(0xFFFECACA),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.5.sp,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                if (showCode) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color(0xFF030812))
                            .verticalScroll(rememberScrollState())
                            .horizontalScroll(rememberScrollState())
                            .padding(14.dp)
                    ) {
                        Text(
                            text = payload.html,
                            color = Color(0xFFBAE6FD),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 15.sp
                        )
                    }
                } else {
                    SandboxedCanvasWebView(
                        html = payload.html,
                        reloadNonce = reloadNonce,
                        onJsError = { msg -> runtimeError = msg },
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }
    }
}

@Composable
private fun CanvasActionChip(label: String, onClick: () -> Unit) {
    Text(
        text = label,
        color = BlueOceanColors.StarlightCyan,
        fontSize = 10.5.sp,
        fontWeight = FontWeight.Medium,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0x280EA5E9))
            .border(1.dp, Color(0x5538BDF8), RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp)
    )
}

private class CanvasJsErrorBridge(
    private val onError: (String) -> Unit
) {
    @JavascriptInterface
    fun onJsError(message: String?, detail: String?) {
        val formatted = buildString {
            append(message?.take(220).orEmpty().ifBlank { "Runtime JS error" })
            if (!detail.isNullOrBlank()) {
                append(" (")
                append(detail.take(80))
                append(")")
            }
        }
        onError(formatted)
    }
}

@SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
@Composable
private fun SandboxedCanvasWebView(
    html: String,
    reloadNonce: Int,
    onJsError: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val currentOnJsError by rememberUpdatedState(onJsError)
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            WebView(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                setBackgroundColor(0xFF040B18.toInt())
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = false
                    allowFileAccess = false
                    allowContentAccess = false
                    blockNetworkLoads = true
                    cacheMode = WebSettings.LOAD_NO_CACHE
                    useWideViewPort = true
                    loadWithOverviewMode = true
                }
                addJavascriptInterface(
                    CanvasJsErrorBridge { msg -> post { currentOnJsError(msg) } },
                    CanvasPreviewEngine.JS_BRIDGE_NAME
                )
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): Boolean {
                        val url = request?.url?.toString().orEmpty()
                        return !url.equals("about:blank", ignoreCase = true)
                    }

                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): WebResourceResponse? {
                        val url = request?.url?.toString().orEmpty()
                        if (!url.equals("about:blank", ignoreCase = true) &&
                            !url.startsWith("data:", ignoreCase = true) &&
                            !url.startsWith("blob:", ignoreCase = true)
                        ) {
                            return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                        }
                        return null
                    }
                }
                // Prevent LazyColumn parent from hijacking horizontal drags/pinches on interactive canvases while keeping vertical scroll smooth
                var downX = 0f
                var downY = 0f
                val touchSlop = android.view.ViewConfiguration.get(ctx).scaledTouchSlop
                setOnTouchListener { v, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            downX = event.x
                            downY = event.y
                        }
                        MotionEvent.ACTION_POINTER_DOWN ->
                            v.parent?.requestDisallowInterceptTouchEvent(true)
                        MotionEvent.ACTION_MOVE -> {
                            val dx = kotlin.math.abs(event.x - downX)
                            val dy = kotlin.math.abs(event.y - downY)
                            if (event.pointerCount > 1 || (dx > touchSlop && dx >= dy * 0.8f)) {
                                v.parent?.requestDisallowInterceptTouchEvent(true)
                            }
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                            v.parent?.requestDisallowInterceptTouchEvent(false)
                    }
                    false
                }
                tag = Pair(html, reloadNonce)
                loadDataWithBaseURL("about:blank", html, "text/html", "utf-8", null)
            }
        },
        update = { webView ->
            val key = Pair(html, reloadNonce)
            if (webView.tag != key) {
                webView.tag = key
                webView.loadDataWithBaseURL("about:blank", html, "text/html", "utf-8", null)
            }
        },
        onRelease = { webView ->
            webView.stopLoading()
            webView.removeJavascriptInterface(CanvasPreviewEngine.JS_BRIDGE_NAME)
            webView.destroy()
        }
    )
}
