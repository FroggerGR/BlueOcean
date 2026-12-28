package com.blueocean.ai.assistant

import android.app.assist.AssistStructure
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.blueocean.ai.MainActivity
import com.blueocean.ai.engine.BlueOceanCoreRuntime
import com.blueocean.ai.engine.PromptBuilder
import com.blueocean.ai.engine.RepetitionGuard
import com.blueocean.ai.engine.ResponseCleaner
import com.blueocean.ai.engine.SessionMode
import com.blueocean.ai.engine.ThinkingLevel
import com.blueocean.ai.voice.VoiceEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Android 15 Default Digital Assistant entry point (Settings -> Default apps -> Digital assistant app).
 */
class BlueOceanVoiceInteractionService : VoiceInteractionService() {
    override fun onReady() {
        super.onReady()
    }

    override fun onLaunchVoiceAssistFromKeyguard() {
        val args = Bundle().apply { putBoolean("from_keyguard", true) }
        showSession(args, VoiceInteractionSession.SHOW_WITH_ASSIST)
    }
}

/**
 * Required RecognitionService companion for Android 11–15 RoleManager.ROLE_ASSISTANT eligibility.
 */
class BlueOceanRecognitionService : RecognitionService() {
    override fun onStartListening(recognizerIntent: Intent?, listener: Callback?) {
        listener?.error(android.speech.SpeechRecognizer.ERROR_CLIENT)
    }

    override fun onCancel(listener: Callback?) = Unit

    override fun onStopListening(listener: Callback?) {
        listener?.endOfSpeech()
    }
}

/**
 * Creates the floating bottom overlay session when the user holds the AI / power / home button on any screen.
 */
class BlueOceanSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession {
        return BlueOceanAssistantSession(this)
    }
}

/**
 * Floating dark-blue pelagic bottom overlay that appears over ANY app screen:
 * - Reads current screen context via onHandleAssist(AssistState) + AccessibilityService fallback
 * - Accepts typed or voice-to-text user input
 * - Streams BlueOcean's local AI response directly over the current app
 * - Offers explicit user-confirmed on-screen interaction (tap, type, scroll, back, home)
 */
class BlueOceanAssistantSession(context: Context) : VoiceInteractionSession(context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var voiceEngine: VoiceEngine? = null
    private var genJob: Job? = null

    private var glowView: PelagicGlowView? = null
    private var sheetContainerView: FrameLayout? = null
    private var screenBadgeView: TextView? = null
    private var responseView: TextView? = null
    private var inputField: EditText? = null
    private var actionConfirmRow: LinearLayout? = null
    private var confirmActionBtn: Button? = null
    private var micBtn: Button? = null

    private var capturedScreenContext: String = ""
    private var capturedAppLabel: String = ""
    private var hasScreenshot: Boolean = false
    private var pendingAction: ScreenAction? = null
    private var isDismissing: Boolean = false

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics
    ).toInt()

    override fun onCreate() {
        super.onCreate()
        voiceEngine = VoiceEngine(context)
    }

    private fun dismissWithAnimation() {
        if (isDismissing) return
        val sheet = sheetContainerView
        if (sheet == null) {
            finish()
            return
        }
        isDismissing = true
        sheet.animate().cancel()
        sheet.animate()
            .translationY(dp(180).toFloat())
            .alpha(0f)
            .setDuration(180L)
            .setInterpolator(android.view.animation.AccelerateInterpolator())
            .withEndAction {
                isDismissing = false
                finish()
            }
            .start()
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        val fromKeyguard = args?.getBoolean("from_keyguard", false) == true
        window?.window?.let { w ->
            w.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(w, false)
            w.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
            if (fromKeyguard) {
                w.addFlags(WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
            }
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
        }
        isDismissing = false
        super.onShow(args, showFlags)
        sheetContainerView?.let { sheet ->
            sheet.animate().cancel()
            sheet.translationY = dp(180).toFloat()
            sheet.alpha = 0f
            sheet.animate()
                .translationY(0f)
                .alpha(1f)
                .setDuration(260L)
                .setInterpolator(android.view.animation.DecelerateInterpolator())
                .start()
        }
        glowView?.startAnimation()
        // Fallback screen context via AccessibilityService if AssistStructure hasn't arrived yet
        if (capturedScreenContext.isBlank() && ScreenInteractionBridge.isConnected()) {
            capturedScreenContext = ScreenInteractionBridge.readActiveScreenSummary(2000)
            updateScreenBadge()
        }
    }

    override fun onHide() {
        sheetContainerView?.animate()?.cancel()
        if (isDismissing) {
            isDismissing = false
            finish()
        }
        glowView?.stopAnimation()
        voiceEngine?.stopListening()
        if (genJob?.isActive == true) {
            BlueOceanCoreRuntime.llamaBridge.cancel()
        }
        genJob?.cancel()
        capturedScreenContext = ""
        capturedAppLabel = ""
        pendingAction = null
        actionConfirmRow?.visibility = View.GONE
        hasScreenshot = false
        super.onHide()
    }

    override fun onDestroy() {
        sheetContainerView?.animate()?.cancel()
        glowView?.stopAnimation()
        if (genJob?.isActive == true) {
            BlueOceanCoreRuntime.llamaBridge.cancel()
        }
        genJob?.cancel()
        voiceEngine?.release()
        voiceEngine = null
        scope.cancel()
        super.onDestroy()
    }

    override fun onHandleAssist(state: AssistState) {
        super.onHandleAssist(state)
        val structure = state.assistStructure ?: return
        val pkg = structure.activityComponent?.packageName.orEmpty()
        val extracted = extractAssistStructureText(structure, maxChars = 2200)
        if (extracted.isNotBlank() && (state.isFocused || capturedScreenContext.isBlank())) {
            capturedScreenContext = extracted
            capturedAppLabel = pkg.substringAfterLast('.').ifBlank { pkg }
            updateScreenBadge()
        }
    }

    override fun onHandleScreenshot(screenshot: Bitmap?) {
        super.onHandleScreenshot(screenshot)
        // Text-only on-device models don't ingest raw bitmaps yet; don't claim visual analysis
        hasScreenshot = false
        updateScreenBadge()
    }

    private fun updateScreenBadge() {
        val label = when {
            capturedAppLabel.isNotBlank() -> "BlueOcean · Reading $capturedAppLabel"
            capturedScreenContext.isNotBlank() -> "BlueOcean · Screen context active"
            else -> "BlueOcean · System AI Overlay"
        }
        screenBadgeView?.text = label
    }

    override fun onCreateContentView(): View {
        val root = FrameLayout(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { dismissWithAnimation() }
        }

        val sheetContainer = FrameLayout(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
            isClickable = true
            isFocusable = true
        }
        sheetContainerView = sheetContainer
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(sheetContainer) { view, insets ->
            val bars = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.navigationBars() or
                    androidx.core.view.WindowInsetsCompat.Type.ime()
            )
            view.setPadding(0, 0, 0, bars.bottom)
            insets
        }

        val pelagic = PelagicGlowView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        glowView = pelagic
        sheetContainer.addView(pelagic)

        val contentCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setPadding(dp(18), dp(28), dp(18), dp(22))
        }

        // Top row: screen status badge + Open App + Close
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val badge = TextView(context).apply {
            text = "BlueOcean · System AI Overlay"
            setTextColor(Color.parseColor("#7DD3FC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        screenBadgeView = badge
        topRow.addView(badge)

        val openAppBtn = makePillButton("Open App", "#1E3A8A") {
            val intent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            finish()
        }
        topRow.addView(openAppBtn)

        val closeBtn = makePillButton("✕", "#1E293B") { dismissWithAnimation() }.apply {
            (layoutParams as? LinearLayout.LayoutParams)?.marginStart = dp(6)
        }
        topRow.addView(closeBtn)
        contentCol.addView(topRow)

        // Quick action chips row
        val chipsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        chipsRow.addView(makePillButton("Summarize screen", "#0E294D") {
            runAssistantQuery("Summarize what is currently on my screen concisely.")
        })
        val scrollBtn = makePillButton("Scroll down", "#0E294D") {
            proposeScreenAction(ScreenAction.ScrollDown, "Scroll down on current screen")
        }.apply {
            (layoutParams as? LinearLayout.LayoutParams)?.marginStart = dp(8)
        }
        chipsRow.addView(scrollBtn)
        contentCol.addView(chipsRow)

        // Scrollable response area
        val scrollBox = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(150)
            ).apply { topMargin = dp(10) }
        }
        val respTv = TextView(context).apply {
            text = "Ask about what's on your screen, or tell me to tap, type, or scroll."
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setLineSpacing(dp(3).toFloat(), 1.0f)
        }
        responseView = respTv
        scrollBox.addView(respTv)
        contentCol.addView(scrollBox)

        // User-confirmed screen action bar (hidden unless an interaction is requested)
        val confirmRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val execBtn = makePillButton("Confirm Action", "#0284C7") {
            val act = pendingAction ?: return@makePillButton
            pendingAction = null
            confirmRow.visibility = View.GONE
            // Hide overlay first so accessibility targets underneath receive focus cleanly
            hide()
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                val (ok, msg) = ScreenInteractionBridge.executeAction(act)
                if (!ok && msg.isNotBlank()) {
                    android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_SHORT).show()
                }
                finish()
            }, 220L)
        }
        confirmActionBtn = execBtn
        confirmRow.addView(execBtn)

        val cancelActBtn = makePillButton("Cancel", "#334155") {
            pendingAction = null
            confirmRow.visibility = View.GONE
        }.apply {
            (layoutParams as? LinearLayout.LayoutParams)?.marginStart = dp(8)
        }
        confirmRow.addView(cancelActBtn)
        actionConfirmRow = confirmRow
        contentCol.addView(confirmRow)

        // Bottom glass input capsule: EditText + Mic + Send
        val inputRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CC091830"))
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), Color.parseColor("#5538BDF8"))
            }
            setPadding(dp(12), dp(6), dp(8), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }

        val edit = EditText(context).apply {
            hint = "Ask BlueOcean about this screen…"
            setHintTextColor(Color.parseColor("#94A3B8"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            background = null
            maxLines = 2
            imeOptions = EditorInfo.IME_ACTION_SEND
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    val q = text.toString().trim()
                    if (q.isNotEmpty()) {
                        setText("")
                        runAssistantQuery(q)
                    }
                    true
                } else false
            }
        }
        inputField = edit
        inputRow.addView(edit)

        val mic = makePillButton("Mic", "#1D4ED8") {
            voiceEngine?.startListening(
                onPartial = { partial -> edit.setText(partial) },
                onFinal = { finalText ->
                    edit.setText("")
                    runAssistantQuery(finalText)
                }
            )
        }
        micBtn = mic
        inputRow.addView(mic)

        val send = makePillButton("Go", "#0EA5E9") {
            val q = edit.text.toString().trim()
            if (q.isNotEmpty()) {
                edit.setText("")
                runAssistantQuery(q)
            }
        }.apply {
            (layoutParams as? LinearLayout.LayoutParams)?.marginStart = dp(6)
        }
        inputRow.addView(send)

        contentCol.addView(inputRow)
        sheetContainer.addView(contentCol)
        root.addView(sheetContainer)
        return root
    }

    private fun makePillButton(label: String, hexBg: String, onClick: () -> Unit): Button {
        return Button(context).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(hexBg))
                cornerRadius = dp(16).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { onClick() }
        }
    }

    private fun proposeScreenAction(action: ScreenAction, description: String) {
        pendingAction = action
        confirmActionBtn?.text = "Confirm: $description"
        actionConfirmRow?.visibility = View.VISIBLE
        responseView?.text = "Ready to $description. Tap Confirm to execute on the active screen."
    }

    private fun runAssistantQuery(query: String) {
        // Check if user explicitly asked for an on-screen interaction (tap / type / scroll / back / home)
        val requestedAction = ScreenInteractionBridge.parseRequestedAction(query)
        if (requestedAction != null) {
            val desc = when (requestedAction) {
                is ScreenAction.ClickText -> "Tap “${requestedAction.label}”"
                is ScreenAction.TypeText -> "Type “${requestedAction.text.take(24)}”"
                ScreenAction.ScrollDown -> "Scroll down"
                ScreenAction.ScrollUp -> "Scroll up"
                ScreenAction.GoBack -> "Go back"
                ScreenAction.GoHome -> "Go home"
            }
            proposeScreenAction(requestedAction, desc)
            return
        }

        genJob?.cancel()
        actionConfirmRow?.visibility = View.GONE
        responseView?.text = "Thinking…"

        genJob = scope.launch {
            val screenCtx = capturedScreenContext.ifBlank {
                ScreenInteractionBridge.readActiveScreenSummary(2000)
            }
            val overlayTemplate = PromptBuilder.chatTemplateForModel(BlueOceanCoreRuntime.loadedModelId)
            val prompt = PromptBuilder.buildChatPrompt(
                userQuery = query,
                thinkingLevel = ThinkingLevel.LOW,
                sessionMode = SessionMode.CHAT,
                screenContext = screenCtx,
                chatTemplate = overlayTemplate
            )
            val acc = StringBuilder()
            var lastUiMs = 0L

            withContext(Dispatchers.IO) {
                runCatching {
                    BlueOceanCoreRuntime.ensureModelLoaded(context)
                    BlueOceanCoreRuntime.withInteractivePriority {
                        BlueOceanCoreRuntime.llamaBridge.generateStream(
                            prompt = prompt,
                            maxTokens = 768,
                            temperature = ThinkingLevel.LOW.temperature,
                            topP = ThinkingLevel.LOW.topP,
                            topK = ThinkingLevel.LOW.topK
                        ).collect { ev ->
                            if (ev.piece.isNotEmpty()) {
                                acc.append(ev.piece)
                                val now = System.currentTimeMillis()
                                if (now - lastUiMs >= 45L) {
                                    lastUiMs = now
                                    val visible = ResponseCleaner.cleanForStreaming(acc.toString(), thinkingPreOpened = false)
                                    val rep = RepetitionGuard.checkStreaming(visible)
                                    if (rep.tripped) {
                                        BlueOceanCoreRuntime.llamaBridge.cancel()
                                        withContext(Dispatchers.Main.immediate) {
                                            responseView?.text = rep.cleanText
                                        }
                                        return@collect
                                    }
                                    withContext(Dispatchers.Main.immediate) {
                                        responseView?.text = visible.ifBlank { "Thinking…" }
                                    }
                                }
                            }
                        }
                    }
                }.onFailure { err ->
                    withContext(Dispatchers.Main.immediate) {
                        responseView?.text = "Open BlueOcean once to finish loading the local model (${err.message})."
                    }
                }
            }

            val finalText = ResponseCleaner.cleanForFinal(acc.toString(), thinkingPreOpened = false)
            if (finalText.isNotBlank()) {
                responseView?.text = finalText
            }
        }
    }

    private fun extractAssistStructureText(structure: AssistStructure, maxChars: Int): String {
        val sb = StringBuilder()
        val pkg = structure.activityComponent?.packageName.orEmpty()
        if (pkg.isNotBlank()) sb.append("App: ").append(pkg).append("\n")
        for (i in 0 until structure.windowNodeCount) {
            if (sb.length >= maxChars) break
            val win = structure.getWindowNodeAt(i)
            val title = win.title?.toString()?.trim().orEmpty()
            if (title.isNotBlank()) sb.append("Window: ").append(title).append("\n")
            traverseViewNode(win.rootViewNode, sb, maxChars)
        }
        return sb.toString().trim()
    }

    private fun traverseViewNode(node: AssistStructure.ViewNode?, sb: StringBuilder, maxChars: Int) {
        if (node == null || sb.length >= maxChars) return
        val inputType = node.inputType
        val inputClass = inputType and InputType.TYPE_MASK_CLASS
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        val isPassword = (inputClass == InputType.TYPE_CLASS_TEXT && (
            variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            )) || (inputClass == InputType.TYPE_CLASS_NUMBER &&
            variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD)
        if (isPassword) return

        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val hint = node.hint?.trim().orEmpty()
        val label = text.ifBlank { desc }.ifBlank { hint }
        if (label.isNotBlank()) {
            val prefix = when {
                node.isClickable -> "[Button] "
                node.isFocused -> "[Focused] "
                else -> ""
            }
            sb.append(prefix).append(label.take(150)).append("\n")
        }
        for (c in 0 until node.childCount) {
            if (sb.length >= maxChars) break
            traverseViewNode(node.getChildAt(c), sb, maxChars)
        }
    }
}
