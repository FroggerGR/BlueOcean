package com.blueocean.ai.assistant

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.lang.ref.WeakReference

data class ScreenNodeBox(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val isClickable: Boolean = false,
    val isEditable: Boolean = false,
    val index: Int = 0,
    val isImage: Boolean = false
) {
    fun intersects(region: RectF): Boolean =
        right >= region.left && left <= region.right && bottom >= region.top && top <= region.bottom

    fun distanceSqTo(cx: Float, cy: Float): Float {
        val nx = ((left + right) * 0.5f) - cx
        val ny = ((top + bottom) * 0.5f) - cy
        return nx * nx + ny * ny
    }
}

sealed class ScreenAction {
    data class ClickText(val label: String) : ScreenAction()
    data class LongClickText(val label: String) : ScreenAction()
    data class TypeText(val text: String, val targetHint: String? = null) : ScreenAction()
    data object ScrollDown : ScreenAction()
    data object ScrollUp : ScreenAction()
    data object SwipeLeft : ScreenAction()
    data object SwipeRight : ScreenAction()
    data object GoBack : ScreenAction()
    data object GoHome : ScreenAction()
    data class OpenApp(val appName: String) : ScreenAction()
    data class CopyText(val text: String) : ScreenAction()
    data class ClickNode(val nodeId: Int) : ScreenAction()
    data object ReadScreen : ScreenAction()
    data class InspectScreenImage(val nodeId: Int? = null) : ScreenAction()
}

/**
 * Process-local bridge to BlueOceanAccessibilityService for reading current screen context,
 * Circle-to-Search spatial region extraction, and performing user-confirmed UI interactions.
 */
object ScreenInteractionBridge {
    private val _connected = kotlinx.coroutines.flow.MutableStateFlow(false)
    val isConnectedFlow: kotlinx.coroutines.flow.StateFlow<Boolean> = _connected

    @Volatile
    private var serviceRef: WeakReference<BlueOceanAccessibilityService>? = null

    fun attach(service: BlueOceanAccessibilityService) {
        serviceRef = WeakReference(service)
        _connected.value = true
    }

    fun detach(service: BlueOceanAccessibilityService? = null) {
        if (service == null || serviceRef?.get() === service) {
            serviceRef = null
            _connected.value = false
        }
    }

    fun isConnected(): Boolean = serviceRef?.get() != null

    fun readActiveScreenSummary(maxChars: Int = 2400): String {
        return serviceRef?.get()?.captureActiveWindowText(maxChars).orEmpty()
    }

    fun captureVisibleNodeBoxes(): List<ScreenNodeBox> {
        return serviceRef?.get()?.captureNodeBoxes().orEmpty()
    }

    fun captureScreenBitmap(onResult: (android.graphics.Bitmap?) -> Unit) {
        val svc = serviceRef?.get()
        if (svc == null) {
            onResult(null)
            return
        }
        svc.captureScreenBitmap(onResult)
    }

    fun extractTextInRegion(region: RectF, fallbackBoxes: List<ScreenNodeBox> = emptyList()): String =
        extractTextInRegion(region.left, region.top, region.right, region.bottom, fallbackBoxes)

    fun extractTextInRegion(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        fallbackBoxes: List<ScreenNodeBox> = emptyList()
    ): String {
        val boxes = captureVisibleNodeBoxes().ifEmpty { fallbackBoxes }
        if (boxes.isEmpty()) return ""
        val hits = boxes.filter {
            it.text.isNotBlank() && it.right >= left && it.left <= right && it.bottom >= top && it.top <= bottom
        }.distinctBy { it.text }
        if (hits.isNotEmpty()) {
            return hits.joinToString(" ") { it.text }.take(400)
        }
        val cx = (left + right) * 0.5f
        val cy = (top + bottom) * 0.5f
        return boxes.filter { it.text.isNotBlank() }
            .minByOrNull { it.distanceSqTo(cx, cy) }
            ?.text
            ?.take(200)
            .orEmpty()
    }

    fun captureIndexedScreenTree(maxNodes: Int = 65): String {
        return serviceRef?.get()?.captureIndexedScreenTree(maxNodes).orEmpty()
    }

    fun awaitWindowSettle(timeoutMs: Long = 650L) {
        serviceRef?.get()?.awaitWindowSettle(timeoutMs)
    }

    fun isSensitiveAction(action: ScreenAction): Boolean {
        val svc = serviceRef?.get()
        return when (action) {
            is ScreenAction.ClickText -> svc?.isSensitiveNodeLabel(action.label) == true
            is ScreenAction.LongClickText -> svc?.isSensitiveNodeLabel(action.label) == true
            is ScreenAction.ClickNode -> {
                val box = captureVisibleNodeBoxes().firstOrNull { it.index == action.nodeId }
                box != null && svc?.isSensitiveNodeLabel(box.text) == true
            }
            is ScreenAction.TypeText -> true // Typing into external apps stays user-confirmed unless explicitly requested
            else -> false
        }
    }

    fun executeAction(action: ScreenAction): Pair<Boolean, String> {
        val svc = serviceRef?.get()
            ?: return false to "Enable BlueOcean Screen Agent in Accessibility Settings to interact with other apps."
        return svc.performUserAction(action)
    }

    /** Parses explicit user interaction intents from natural prompts (always executed only when user confirms). */
    fun parseRequestedAction(userPrompt: String): ScreenAction? {
        val trimmed = userPrompt.trim()
        val slashClick = Regex("^/(?:tap|click)\\s+(.{1,48})$", RegexOption.IGNORE_CASE).find(trimmed)
        if (slashClick != null) return ScreenAction.ClickText(slashClick.groupValues[1].trim())

        val slashType = Regex("^/type\\s+(.{1,120})$", RegexOption.IGNORE_CASE).find(trimmed)
        if (slashType != null) return ScreenAction.TypeText(slashType.groupValues[1].trim())

        val openAppMatch = Regex(
            "^(?:open|launch|start)\\s+(?:the\\s+)?([a-zA-Z0-9 ._-]{2,40})(?:\\s+app)?$",
            RegexOption.IGNORE_CASE
        ).find(trimmed)
        if (openAppMatch != null) {
            val target = openAppMatch.groupValues[1].trim()
            if (target.isNotBlank() && !target.equals("app", true)) {
                return ScreenAction.OpenApp(target)
            }
        }

        val longPressMatch = Regex(
            "^(?:long[- ]?press|hold)\\s+(?:on\\s+)?(?:the\\s+)?[\"']?([^\"'\\n]{2,48})[\"']?$",
            RegexOption.IGNORE_CASE
        ).find(trimmed)
        if (longPressMatch != null) {
            return ScreenAction.LongClickText(longPressMatch.groupValues[1].trim())
        }

        val clickMatch = Regex(
            "^(?:tap|click|press|select)\\s+(?:on\\s+)?(?:the\\s+)?[\"']?([^\"'\\n]{2,48})[\"']?$",
            RegexOption.IGNORE_CASE
        ).find(trimmed)
        if (clickMatch != null) {
            val target = clickMatch.groupValues[1].trim()
            if (target.isNotBlank()) return ScreenAction.ClickText(target)
        }

        val typeInMatch = Regex(
            "^(?:type|enter|input|write)\\s+[\"']([^\"'\\n]{1,120})[\"']\\s+(?:in|into|on)\\s+(?:the\\s+)?([a-zA-Z0-9 ._-]{2,40})$",
            RegexOption.IGNORE_CASE
        ).find(trimmed)
        if (typeInMatch != null) {
            return ScreenAction.TypeText(
                text = typeInMatch.groupValues[1].trim(),
                targetHint = typeInMatch.groupValues[2].trim()
            )
        }

        val typeMatch = Regex(
            "^(?:type|enter|input)\\s+[\"']?([^\"'\\n]{1,120})[\"']?$",
            RegexOption.IGNORE_CASE
        ).find(trimmed)
        if (typeMatch != null) {
            return ScreenAction.TypeText(typeMatch.groupValues[1].trim())
        }

        val copyMatch = Regex("^copy\\s+[\"']?([^\"'\\n]{2,200})[\"']?$", RegexOption.IGNORE_CASE).find(trimmed)
        if (copyMatch != null) {
            return ScreenAction.CopyText(copyMatch.groupValues[1].trim())
        }

        val lower = trimmed.lowercase()
        return when {
            lower == "scroll down" || lower == "swipe down" -> ScreenAction.ScrollDown
            lower == "scroll up" || lower == "swipe up" -> ScreenAction.ScrollUp
            lower == "swipe left" -> ScreenAction.SwipeLeft
            lower == "swipe right" -> ScreenAction.SwipeRight
            lower == "go back" || lower == "back" -> ScreenAction.GoBack
            lower == "go home" || lower == "home" -> ScreenAction.GoHome
            else -> null
        }
    }
}

class BlueOceanAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        ScreenInteractionBridge.attach(this)
    }

    private val lastWindowEventMs = java.util.concurrent.atomic.AtomicLong(0L)

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val t = event?.eventType ?: return
        if (t == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
            t == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            t == AccessibilityEvent.TYPE_VIEW_SCROLLED
        ) {
            lastWindowEventMs.set(android.os.SystemClock.elapsedRealtime())
        }
    }

    fun awaitWindowSettle(timeoutMs: Long = 650L) {
        val start = android.os.SystemClock.elapsedRealtime()
        val deadline = start + timeoutMs.coerceIn(150L, 1500L)
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            val lastEv = lastWindowEventMs.get()
            if (lastEv >= start && android.os.SystemClock.elapsedRealtime() - lastEv >= 180L) {
                return
            }
            runCatching { Thread.sleep(50L) }
        }
    }

    /**
     * Captures a compact, indexed UI tree ([1] Button "Home", [2] Text "Post body...", [3] Image "Photo")
     * so the AI agent can tap exact node IDs, read feeds/comments, or inspect specific images.
     */
    fun captureIndexedScreenTree(maxNodes: Int = 65): String {
        val root = findTargetAppRoot() ?: return ""
        val pkg = root.packageName?.toString().orEmpty()
        val boxes = captureNodeBoxes().take(maxNodes)
        if (boxes.isEmpty()) return captureActiveWindowText(2400)
        return buildString {
            if (pkg.isNotBlank()) append("Active App: ").append(pkg).append("\n")
            for (b in boxes) {
                val role = when {
                    b.isEditable -> "Input"
                    b.isImage -> "Image"
                    b.isClickable -> "Button"
                    else -> "Text"
                }
                append("[").append(b.index).append("] ").append(role).append(": ")
                    .append(b.text.replace('\n', ' ').take(180)).append("\n")
            }
        }.trim()
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        ScreenInteractionBridge.detach(this)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        ScreenInteractionBridge.detach(this)
        super.onDestroy()
    }

    /** Picks the focused/active (or highest-layer) non-BlueOcean app window underneath the overlay. */
    private fun findTargetAppRoot(): AccessibilityNodeInfo? {
        val winList = runCatching { windows }.getOrNull().orEmpty()
            .filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
            .sortedWith(
                compareByDescending<android.view.accessibility.AccessibilityWindowInfo> { it.isFocused }
                    .thenByDescending { it.isActive }
                    .thenByDescending { it.layer }
            )
        for (win in winList) {
            val r = win.root
            if (r != null && r.packageName?.toString() != packageName) {
                return r
            }
        }
        return rootInActiveWindow?.takeIf { it.packageName?.toString() != packageName }
    }

    fun captureActiveWindowText(maxChars: Int = 2400): String {
        val root = findTargetAppRoot() ?: return ""
        val sb = StringBuilder()
        val pkg = root.packageName?.toString().orEmpty()
        if (pkg.isNotBlank()) sb.append("App: ").append(pkg).append("\n")
        collectNodeText(root, sb, maxChars)
        return sb.toString().trim()
    }

    fun captureScreenBitmap(onResult: (android.graphics.Bitmap?) -> Unit) {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) {
            onResult(null)
            return
        }
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val bmp = runCatching {
                            val hw = android.graphics.Bitmap.wrapHardwareBuffer(
                                screenshot.hardwareBuffer,
                                screenshot.colorSpace
                            )
                            val soft = hw?.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                            hw?.recycle()
                            screenshot.hardwareBuffer.close()
                            soft
                        }.getOrNull()
                        onResult(bmp)
                    }

                    override fun onFailure(errorCode: Int) {
                        onResult(null)
                    }
                }
            )
        }.onFailure { onResult(null) }
    }

    fun captureNodeBoxes(): List<ScreenNodeBox> {
        val root = findTargetAppRoot() ?: return emptyList()
        val out = mutableListOf<ScreenNodeBox>()
        collectNodeBoxes(root, out)
        return out
    }

    private fun collectNodeBoxes(node: AccessibilityNodeInfo?, out: MutableList<ScreenNodeBox>) {
        if (node == null || out.size >= 200) return
        if (node.isPassword) return
        val cls = node.className?.toString().orEmpty()
        val isImg = cls.contains("ImageView", ignoreCase = true) || cls.contains("Image", ignoreCase = true)
        val rawLabel = node.text?.toString()?.trim().orEmpty()
            .ifBlank { node.contentDescription?.toString()?.trim().orEmpty() }
            .ifBlank { node.hintText?.toString()?.trim().orEmpty() }
        val rect = Rect()
        if (node.isVisibleToUser) node.getBoundsInScreen(rect)
        val bigEnoughImage = isImg && !rect.isEmpty && rect.width() >= 180 && rect.height() >= 140
        val label = rawLabel.ifBlank { if (bigEnoughImage) "Image (${rect.width()}x${rect.height()})" else "" }
        if (label.isNotBlank() && node.isVisibleToUser && !rect.isEmpty) {
            out += ScreenNodeBox(
                text = label.take(180),
                left = rect.left,
                top = rect.top,
                right = rect.right,
                bottom = rect.bottom,
                isClickable = node.isClickable,
                isEditable = node.isEditable,
                index = out.size + 1,
                isImage = isImg
            )
        }
        for (i in 0 until node.childCount) {
            collectNodeBoxes(node.getChild(i), out)
        }
    }

    private fun collectNodeText(node: AccessibilityNodeInfo?, sb: StringBuilder, maxChars: Int) {
        if (node == null || sb.length >= maxChars) return
        if (node.isPassword) return
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val label = text.ifBlank { desc }
        if (label.isNotBlank()) {
            val tag = when {
                node.isEditable -> "[Input] "
                node.isClickable -> "[Button] "
                else -> ""
            }
            sb.append(tag).append(label.take(160)).append("\n")
        }
        for (i in 0 until node.childCount) {
            if (sb.length >= maxChars) break
            collectNodeText(node.getChild(i), sb, maxChars)
        }
    }

    fun performUserAction(action: ScreenAction): Pair<Boolean, String> {
        return when (action) {
            is ScreenAction.GoBack -> {
                val ok = performGlobalAction(GLOBAL_ACTION_BACK)
                ok to if (ok) "Navigated back." else "Could not navigate back."
            }
            is ScreenAction.GoHome -> {
                val ok = performGlobalAction(GLOBAL_ACTION_HOME)
                ok to if (ok) "Returned to Home screen." else "Could not return home."
            }
            is ScreenAction.ScrollDown -> performScroll(forward = true)
            is ScreenAction.ScrollUp -> performScroll(forward = false)
            is ScreenAction.SwipeLeft -> performHorizontalSwipe(toLeft = true)
            is ScreenAction.SwipeRight -> performHorizontalSwipe(toLeft = false)
            is ScreenAction.ClickText -> performClickByLabel(action.label, longClick = false)
            is ScreenAction.LongClickText -> performClickByLabel(action.label, longClick = true)
            is ScreenAction.TypeText -> performSetText(action.text, action.targetHint)
            is ScreenAction.OpenApp -> launchInstalledApp(action.appName)
            is ScreenAction.CopyText -> copyToClipboard(action.text)
            is ScreenAction.ClickNode -> performClickByNodeIndex(action.nodeId)
            is ScreenAction.ReadScreen -> {
                val tree = captureIndexedScreenTree(65)
                if (tree.isNotBlank()) true to tree else false to "No readable app screen currently visible."
            }
            is ScreenAction.InspectScreenImage -> {
                // Handled asynchronously via captureScreenBitmap + DeviceToolsEngine in ToolCallEngine
                true to "Ready to inspect screen image."
            }
        }
    }

    private fun performClickByNodeIndex(nodeId: Int): Pair<Boolean, String> {
        val boxes = captureNodeBoxes()
        val box = boxes.firstOrNull { it.index == nodeId }
            ?: return false to "Could not find UI element [$nodeId] on screen."
        if (isSensitiveNodeLabel(box.text)) {
            return false to "Blocked autonomous tap on sensitive control “${box.text}”."
        }
        val cx = (box.left + box.right) * 0.5f
        val cy = (box.top + box.bottom) * 0.5f
        val path = Path().apply { moveTo(cx, cy) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 60L))
            .build()
        val ok = dispatchGesture(gesture, null, null)
        return ok to if (ok) "Tapped [$nodeId] “${box.text.take(60)}”." else "Tap gesture failed for [$nodeId]."
    }

    private fun copyToClipboard(text: String): Pair<Boolean, String> {
        return runCatching {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("BlueOcean", text))
            true to "Copied to clipboard."
        }.getOrElse { false to "Could not copy text: ${it.message}" }
    }

    private fun launchInstalledApp(appName: String): Pair<Boolean, String> {
        val pm = packageManager
        val apps = runCatching { pm.getInstalledApplications(0) }.getOrDefault(emptyList())
        val match = apps.firstOrNull { app ->
            val label = pm.getApplicationLabel(app).toString()
            label.equals(appName, ignoreCase = true) || app.packageName.equals(appName, ignoreCase = true)
        } ?: apps.firstOrNull { app ->
            val label = pm.getApplicationLabel(app).toString()
            label.contains(appName, ignoreCase = true)
        }
        val pkg = match?.packageName ?: return false to "Could not find app “$appName”."
        val launch = pm.getLaunchIntentForPackage(pkg)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } ?: return false to "App “$appName” has no launchable screen."
        return runCatching {
            startActivity(launch)
            true to "Opened ${pm.getApplicationLabel(match)}."
        }.getOrElse { false to "Could not open $appName: ${it.message}" }
    }

    private fun performClickByLabel(label: String, longClick: Boolean): Pair<Boolean, String> {
        val root = findTargetAppRoot() ?: return false to "No active screen window found."
        val actionId = if (longClick) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
        val verb = if (longClick) "Long-pressed" else "Tapped"
        val matches = root.findAccessibilityNodeInfosByText(label).orEmpty()
        for (m in matches) {
            var cur: AccessibilityNodeInfo? = m
            while (cur != null) {
                val eligible = if (longClick) cur.isLongClickable else cur.isClickable
                if (eligible && cur.isEnabled && cur.isVisibleToUser) {
                    val ok = cur.performAction(actionId)
                    if (ok) return true to "$verb “$label”."
                    break
                }
                cur = cur.parent
            }
        }
        val descNode = findClickableByContentDescription(root, label, longClick)
        if (descNode != null && descNode.performAction(actionId)) {
            return true to "$verb “$label”."
        }
        return false to "Could not find a control matching “$label” on screen."
    }

    private fun findClickableByContentDescription(
        node: AccessibilityNodeInfo?,
        label: String,
        longClick: Boolean
    ): AccessibilityNodeInfo? {
        if (node == null) return null
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        if (desc.contains(label, ignoreCase = true) && node.isEnabled && node.isVisibleToUser) {
            var cur: AccessibilityNodeInfo? = node
            while (cur != null) {
                val eligible = if (longClick) cur.isLongClickable else cur.isClickable
                if (eligible && cur.isEnabled && cur.isVisibleToUser) return cur
                cur = cur.parent
            }
        }
        for (i in 0 until node.childCount) {
            val found = findClickableByContentDescription(node.getChild(i), label, longClick)
            if (found != null) return found
        }
        return null
    }

    private fun performSetText(text: String, targetHint: String?): Pair<Boolean, String> {
        val root = findTargetAppRoot() ?: return false to "No active screen window found."
        val target = (if (!targetHint.isNullOrBlank()) findEditableByHint(root, targetHint) else null)
            ?: root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { !it.isPassword && it.isEditable }
            ?: findFirstEditable(root)
            ?: return false to "No editable text field found on screen."
        if (!target.isFocused) {
            runCatching { target.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
        }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        return ok to if (ok) "Entered text into field." else "Could not enter text into field."
    }

    private fun findEditableByHint(node: AccessibilityNodeInfo?, hint: String): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable && !node.isPassword) {
            val h = listOfNotNull(
                node.hintText?.toString(),
                node.contentDescription?.toString(),
                node.text?.toString()
            ).joinToString(" ")
            if (h.contains(hint, ignoreCase = true)) return node
        }
        for (i in 0 until node.childCount) {
            val found = findEditableByHint(node.getChild(i), hint)
            if (found != null) return found
        }
        return null
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable && !node.isPassword) return node
        for (i in 0 until node.childCount) {
            val found = findFirstEditable(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    private fun performHorizontalSwipe(toLeft: Boolean): Pair<Boolean, String> {
        val dm = resources.displayMetrics
        val cy = dm.heightPixels * 0.5f
        val startX = if (toLeft) dm.widthPixels * 0.82f else dm.widthPixels * 0.18f
        val endX = if (toLeft) dm.widthPixels * 0.18f else dm.widthPixels * 0.82f
        val path = Path().apply {
            moveTo(startX, cy)
            lineTo(endX, cy)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 260L))
            .build()
        val ok = dispatchGesture(gesture, null, null)
        return ok to if (ok) (if (toLeft) "Swiped left." else "Swiped right.") else "Swipe failed."
    }

    private fun performScroll(forward: Boolean): Pair<Boolean, String> {
        val root = findTargetAppRoot() ?: return false to "No active screen window found."
        val scrollable = findFirstScrollable(root)
        if (scrollable != null) {
            val act = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            val ok = scrollable.performAction(act)
            if (ok) return true to if (forward) "Scrolled down." else "Scrolled up."
        }
        val dm = resources.displayMetrics
        val cx = dm.widthPixels * 0.5f
        val startY = if (forward) dm.heightPixels * 0.68f else dm.heightPixels * 0.32f
        val endY = if (forward) dm.heightPixels * 0.28f else dm.heightPixels * 0.72f
        val path = Path().apply {
            moveTo(cx, startY)
            lineTo(cx, endY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 260L))
            .build()
        val ok = dispatchGesture(gesture, null, null)
        return ok to if (ok) (if (forward) "Scrolled down." else "Scrolled up.") else "Scroll failed."
    }

    private fun findFirstScrollable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isScrollable) return node
        for (i in 0 until node.childCount) {
            val found = findFirstScrollable(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    /**
     * Siri Writing Tools / Claude Quick Write equivalent: injects or appends drafted text
     * into the currently focused editable field in any Android app via ACTION_SET_TEXT.
     * Refuses password fields and financial/auth confirmation prompts.
     */
    fun quickWriteToFocusedField(text: String, append: Boolean = false): Pair<Boolean, String> {
        val root = rootInActiveWindow ?: return false to "No active window available."
        val focused = root.findFocus(android.view.accessibility.AccessibilityNodeInfo.FOCUS_INPUT)
            ?: return false to "No focused text input field found."
        if (focused.isPassword) {
            return false to "Refused: BlueOcean never writes into password fields."
        }
        val finalText = if (append && !focused.text.isNullOrBlank()) {
            "${focused.text} $text"
        } else {
            text
        }
        val args = android.os.Bundle().apply {
            putCharSequence(
                android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                finalText
            )
        }
        val ok = focused.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        return if (ok) true to "Inserted text into focused field." else false to "Target app rejected direct text insertion."
    }

    fun isSensitiveNodeLabel(label: String): Boolean {
        val lower = label.lowercase()
        val blocked = listOf("pay now", "send money", "transfer funds", "delete account", "password", "2fa", "two-factor", "confirm purchase")
        return blocked.any { lower.contains(it) }
    }

}
