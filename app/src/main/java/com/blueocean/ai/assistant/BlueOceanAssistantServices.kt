package com.blueocean.ai.assistant

import android.app.assist.AssistStructure
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.blueocean.ai.MainActivity
import com.blueocean.ai.engine.BlueOceanCoreRuntime
import com.blueocean.ai.engine.ChatTemplate
import com.blueocean.ai.engine.PromptBuilder
import com.blueocean.ai.engine.RepetitionGuard
import com.blueocean.ai.engine.ResponseCleaner
import com.blueocean.ai.engine.SessionMode
import com.blueocean.ai.engine.ThinkingLevel
import com.blueocean.ai.engine.ToolCallEngine
import com.blueocean.ai.search.SearchConfig
import com.blueocean.ai.search.WebSearchEngine
import com.blueocean.ai.search.WebSource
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
 * Creates the modern Gemini-style floating overlay session when the user holds the AI / power / home button on any screen.
 */
class BlueOceanSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession {
        return BlueOceanAssistantSession(this)
    }
}

/**
 * Modern Gemini-level floating dark-blue pelagic bottom overlay that appears over ANY app screen:
 * - Circle to Search: interactive full-screen lasso/tap region extraction + instant live web search & AI analysis
 * - Full Screen Understanding: AssistStructure + AccessibilityService spatial node fallback
 * - Premier Tool Calling: web_search, fetch_url, calculate, and screen_action right inside the overlay
 * - Live Voice handoff, Copy response, Clickable inline Web Sources, and user-confirmed Screen Agent actions
 */
class BlueOceanAssistantSession(context: Context) : VoiceInteractionSession(context) {

    companion object {
        const val EXTRA_LAUNCH_VOICE_CALL = "blueocean_launch_voice_call"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var voiceEngine: VoiceEngine? = null
    private var genJob: Job? = null

    private var glowView: PelagicGlowView? = null
    private var sheetContainerView: FrameLayout? = null
    private var circleOverlayView: CircleToSearchOverlayView? = null
    private var screenBadgeView: TextView? = null
    private var responseView: TextView? = null
    private var sourcesStripRow: LinearLayout? = null
    private var sourcesScroll: HorizontalScrollView? = null
    private var copyBtn: Button? = null
    private var inputField: EditText? = null
    private var actionConfirmRow: LinearLayout? = null
    private var confirmActionBtn: Button? = null
    private var micBtn: Button? = null

    private var capturedScreenContext: String = ""
    private var capturedAppLabel: String = ""
    private val capturedNodeBoxes = mutableListOf<ScreenNodeBox>()
    private var capturedScreenshot: Bitmap? = null
    private var pendingAction: ScreenAction? = null
    private var isDismissing: Boolean = false
    private var lastFinalAnswer: String = ""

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
        circleOverlayView?.visibility = View.GONE
        sheet.animate().cancel()
        sheet.animate()
            .translationY(dp(220).toFloat())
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
            @Suppress("DEPRECATION")
            w.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
            if (fromKeyguard) {
                @Suppress("DEPRECATION")
                w.addFlags(WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
            }
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        isDismissing = false
        super.onShow(args, showFlags)
        sheetContainerView?.let { sheet ->
            sheet.visibility = View.VISIBLE
            sheet.animate().cancel()
            sheet.translationY = dp(220).toFloat()
            sheet.alpha = 0f
            sheet.animate()
                .translationY(0f)
                .alpha(1f)
                .setDuration(260L)
                .setInterpolator(android.view.animation.DecelerateInterpolator())
                .start()
        }
        glowView?.startAnimation()
        if (capturedScreenContext.isBlank() && ScreenInteractionBridge.isConnected()) {
            capturedScreenContext = ScreenInteractionBridge.readActiveScreenSummary(2400)
            updateScreenBadge()
        }
    }

    override fun onHide() {
        sheetContainerView?.animate()?.cancel()
        circleOverlayView?.visibility = View.GONE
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
        capturedNodeBoxes.clear()
        capturedScreenshot = null
        pendingAction = null
        lastFinalAnswer = ""
        actionConfirmRow?.visibility = View.GONE
        sourcesScroll?.visibility = View.GONE
        copyBtn?.visibility = View.GONE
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
        val boxes = mutableListOf<ScreenNodeBox>()
        val extracted = extractAssistStructureText(structure, maxChars = 2400, boxesOut = boxes)
        if (extracted.isNotBlank() && (state.isFocused || capturedScreenContext.isBlank())) {
            capturedScreenContext = extracted
            capturedAppLabel = pkg.substringAfterLast('.').ifBlank { pkg }
            capturedNodeBoxes.clear()
            capturedNodeBoxes.addAll(boxes)
            updateScreenBadge()
        }
    }

    override fun onHandleScreenshot(screenshot: Bitmap?) {
        super.onHandleScreenshot(screenshot)
        capturedScreenshot = screenshot
        circleOverlayView?.setScreenshot(screenshot)
        updateScreenBadge()
    }

    private fun updateScreenBadge() {
        val label = when {
            capturedAppLabel.isNotBlank() && capturedScreenshot != null -> "BlueOcean · $capturedAppLabel + Visual"
            capturedAppLabel.isNotBlank() -> "BlueOcean · Reading $capturedAppLabel"
            capturedScreenContext.isNotBlank() -> "BlueOcean · Screen context active"
            else -> "BlueOcean · System AI"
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

        // Full-screen Circle to Search canvas (shown on demand)
        val circleOverlay = CircleToSearchOverlayView(
            context = context,
            onRegionSelected = { rect -> handleCircleToSearchRegion(rect) },
            onCancel = {
                circleOverlayView?.visibility = View.GONE
                sheetContainerView?.visibility = View.VISIBLE
            }
        ).apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        circleOverlayView = circleOverlay

        // Floating modern Gemini-style dark-glass bottom sheet
        val sheetContainer = FrameLayout(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            ).apply {
                setMargins(dp(10), 0, dp(10), dp(10))
            }
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E6061328"))
                cornerRadius = dp(28).toFloat()
                setStroke(dp(1), Color.parseColor("#6638BDF8"))
            }
            clipToOutline = true
            isClickable = true
            isFocusable = true
        }
        sheetContainerView = sheetContainer
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(sheetContainer) { view, insets ->
            val bars = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.navigationBars() or
                    androidx.core.view.WindowInsetsCompat.Type.ime()
            )
            (view.layoutParams as? FrameLayout.LayoutParams)?.bottomMargin = bars.bottom + dp(10)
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
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        // Drag handle pill
        val handle = View(context).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#5594A3B8"))
                cornerRadius = dp(3).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(10)
            }
        }
        contentCol.addView(handle)

        // Top row: screen status badge + Live Voice + Open App + Close
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val badge = TextView(context).apply {
            text = "BlueOcean · System AI"
            setTextColor(Color.parseColor("#7DD3FC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        screenBadgeView = badge
        topRow.addView(badge)

        val liveVoiceBtn = makePillButton("Live", "#0284C7") {
            val intent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(EXTRA_LAUNCH_VOICE_CALL, true)
            }
            context.startActivity(intent)
            finish()
        }
        topRow.addView(liveVoiceBtn)

        val openAppBtn = makePillButton("App", "#1E3A8A") {
            val intent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            context.startActivity(intent)
            finish()
        }.apply {
            (layoutParams as? LinearLayout.LayoutParams)?.marginStart = dp(6)
        }
        topRow.addView(openAppBtn)

        val closeBtn = makePillButton("✕", "#1E293B") { dismissWithAnimation() }.apply {
            (layoutParams as? LinearLayout.LayoutParams)?.marginStart = dp(6)
        }
        topRow.addView(closeBtn)
        contentCol.addView(topRow)

        // Horizontally scrollable modern Gemini action chips
        val chipsScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        val chipsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        chipsRow.addView(makePillButton("◎ Circle to Search", "#0369A1") {
            startCircleToSearchMode()
        })
        chipsRow.addView(makePillButton("Analyze screen", "#0E294D") {
            runAssistantQuery("Analyze what is on my screen right now, summarize key points, and suggest helpful next actions.")
        }.apply { (layoutParams as? LinearLayout.LayoutParams)?.marginStart = dp(7) })
        chipsRow.addView(makePillButton("Web search", "#0E294D") {
            val hintText = capturedScreenContext.lines().drop(1).firstOrNull()?.take(60).orEmpty()
            if (hintText.isNotBlank()) {
                runAssistantQuery("Search the web for more details about: $hintText", forceWebSearch = true)
            } else {
                inputField?.requestFocus()
                responseView?.text = "Type or speak what you want me to search on the web."
            }
        }.apply { (layoutParams as? LinearLayout.LayoutParams)?.marginStart = dp(7) })
        chipsRow.addView(makePillButton("Copy screen", "#0E294D") {
            val txt = capturedScreenContext.ifBlank { ScreenInteractionBridge.readActiveScreenSummary(2400) }
            if (txt.isNotBlank()) {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Screen Text", txt))
                Toast.makeText(context, "Copied screen text to clipboard", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(context, "No screen text captured yet", Toast.LENGTH_SHORT).show()
            }
        }.apply { (layoutParams as? LinearLayout.LayoutParams)?.marginStart = dp(7) })
        chipsRow.addView(makePillButton("Scroll", "#0E294D") {
            proposeScreenAction(ScreenAction.ScrollDown, "Scroll down")
        }.apply { (layoutParams as? LinearLayout.LayoutParams)?.marginStart = dp(7) })
        chipsRow.addView(makePillButton("Back", "#0E293B") {
            proposeScreenAction(ScreenAction.GoBack, "Go back")
        }.apply { (layoutParams as? LinearLayout.LayoutParams)?.marginStart = dp(7) })
        chipsScroll.addView(chipsRow)
        contentCol.addView(chipsScroll)

        // Scrollable response area
        val scrollBox = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(180)
            ).apply { topMargin = dp(10) }
        }
        val respTv = TextView(context).apply {
            text = "Circle anything on screen, ask a question, search the web, or tell me to tap, type, open an app, or scroll."
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setLineSpacing(dp(3).toFloat(), 1.0f)
            setTextIsSelectable(true)
        }
        responseView = respTv
        scrollBox.addView(respTv)
        contentCol.addView(scrollBox)

        // Inline clickable Web Sources strip + Copy response button
        val sourcesHScroll = HorizontalScrollView(context).apply {
            visibility = View.GONE
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val srcRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        sourcesStripRow = srcRow
        sourcesHScroll.addView(srcRow)
        sourcesScroll = sourcesHScroll
        contentCol.addView(sourcesHScroll)

        val copyResponseBtn = makePillButton("Copy Answer", "#1E293B") {
            if (lastFinalAnswer.isNotBlank()) {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("BlueOcean Answer", lastFinalAnswer))
                Toast.makeText(context, "Copied answer", Toast.LENGTH_SHORT).show()
            }
        }.apply {
            visibility = View.GONE
            (layoutParams as? LinearLayout.LayoutParams)?.topMargin = dp(6)
        }
        copyBtn = copyResponseBtn
        contentCol.addView(copyResponseBtn)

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
            hide()
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                val (ok, msg) = ScreenInteractionBridge.executeAction(act)
                if (msg.isNotBlank()) {
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                }
                if (ok || msg.isNotBlank()) finish()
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
                setStroke(dp(1), Color.parseColor("#6638BDF8"))
            }
            setPadding(dp(14), dp(6), dp(8), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }

        val edit = EditText(context).apply {
            hint = "Ask BlueOcean, search, or command screen…"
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
        root.addView(circleOverlay)
        return root
    }

    private fun startCircleToSearchMode() {
        sheetContainerView?.visibility = View.GONE
        circleOverlayView?.apply {
            setScreenshot(capturedScreenshot)
            resetSelection()
            visibility = View.VISIBLE
        }
    }

    private fun handleCircleToSearchRegion(region: RectF) {
        circleOverlayView?.visibility = View.GONE
        sheetContainerView?.visibility = View.VISIBLE
        val extracted = ScreenInteractionBridge.extractTextInRegion(region, capturedNodeBoxes)
        if (extracted.isNotBlank()) {
            screenBadgeView?.text = "BlueOcean · Circled: “${extracted.take(28)}”"
            runAssistantQuery(
                query = "Search and explain what the user circled on screen: \"$extracted\"",
                forceWebSearch = true,
                explicitSearchQuery = extracted
            )
        } else {
            val fallbackCtx = capturedScreenContext.ifBlank { ScreenInteractionBridge.readActiveScreenSummary(1600) }
            if (fallbackCtx.isNotBlank()) {
                runAssistantQuery(
                    query = "The user circled a visual area on screen. Using the screen context, explain what it is and search for relevant info if helpful.",
                    forceWebSearch = false
                )
            } else {
                responseView?.text = "Couldn't read text in that circled area. Enable BlueOcean Screen Agent in Accessibility Settings or type what you circled below."
            }
        }
    }

    private fun renderInlineSources(sources: List<WebSource>) {
        val row = sourcesStripRow ?: return
        row.removeAllViews()
        if (sources.isEmpty()) {
            sourcesScroll?.visibility = View.GONE
            return
        }
        sourcesScroll?.visibility = View.VISIBLE
        sources.take(5).forEachIndexed { idx, src ->
            val chip = makePillButton("${src.domain.take(18)} · ${src.title.take(22)}", "#0F294A") {
                runCatching {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(src.url)).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    finish()
                }
            }.apply {
                if (idx > 0) (layoutParams as? LinearLayout.LayoutParams)?.marginStart = dp(6)
            }
            row.addView(chip)
        }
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

    private fun describeScreenAction(action: ScreenAction): String = when (action) {
        is ScreenAction.ClickText -> "Tap “${action.label}”"
        is ScreenAction.LongClickText -> "Long-press “${action.label}”"
        is ScreenAction.TypeText -> "Type “${action.text.take(24)}”"
        ScreenAction.ScrollDown -> "Scroll down"
        ScreenAction.ScrollUp -> "Scroll up"
        ScreenAction.SwipeLeft -> "Swipe left"
        ScreenAction.SwipeRight -> "Swipe right"
        ScreenAction.GoBack -> "Go back"
        ScreenAction.GoHome -> "Go home"
        is ScreenAction.OpenApp -> "Open ${action.appName}"
        is ScreenAction.CopyText -> "Copy text"
    }

    private fun proposeScreenAction(action: ScreenAction, description: String) {
        pendingAction = action
        confirmActionBtn?.text = "Confirm: $description"
        actionConfirmRow?.visibility = View.VISIBLE
        responseView?.text = "Ready to $description. Tap Confirm to execute on the active screen."
    }

    private fun runAssistantQuery(
        query: String,
        forceWebSearch: Boolean = false,
        explicitSearchQuery: String? = null
    ) {
        // 1. Direct deterministic screen action match
        val requestedAction = ScreenInteractionBridge.parseRequestedAction(query)
        if (requestedAction != null) {
            proposeScreenAction(requestedAction, describeScreenAction(requestedAction))
            return
        }

        genJob?.cancel()
        actionConfirmRow?.visibility = View.GONE
        sourcesScroll?.visibility = View.GONE
        copyBtn?.visibility = View.GONE
        lastFinalAnswer = ""
        responseView?.text = if (forceWebSearch) "Searching live web…" else "Thinking…"

        genJob = scope.launch {
            val screenCtx = capturedScreenContext.ifBlank {
                ScreenInteractionBridge.readActiveScreenSummary(2400)
            }
            var liveSources = emptyList<WebSource>()
            var sourcesBlock = ""
            if (forceWebSearch || WebSearchEngine.shouldSearchWeb(query)) {
                val searchQ = explicitSearchQuery ?: WebSearchEngine.extractSearchKeywords(query).ifBlank { query }
                val outcome = withContext(Dispatchers.IO) {
                    BlueOceanCoreRuntime.searchEngine.searchAndFetch(searchQ, SearchConfig(maxResults = 4), prePlanned = true)
                }
                liveSources = outcome.sources
                if (liveSources.isNotEmpty()) {
                    sourcesBlock = liveSources.joinToString("\n\n") { s ->
                        "[${s.index}] ${s.title} (${s.domain})\n${s.fullText.ifBlank { s.snippet }.take(450)}"
                    }
                    renderInlineSources(liveSources)
                }
            }

            val overlayTemplate = PromptBuilder.chatTemplateForModel(BlueOceanCoreRuntime.loadedModelId)
            var currentPrompt = PromptBuilder.buildChatPrompt(
                userQuery = query,
                thinkingLevel = ThinkingLevel.LOW,
                sessionMode = SessionMode.CHAT,
                sourcesBlock = sourcesBlock,
                screenContext = screenCtx,
                chatTemplate = overlayTemplate,
                enableTools = true,
                includeScreenTools = true
            )

            var finalClean = ""
            withContext(Dispatchers.IO) {
                runCatching {
                    BlueOceanCoreRuntime.ensureModelLoaded(context)
                    var round = 0
                    while (round < 3) {
                        round++
                        val acc = StringBuilder()
                        var lastUiMs = 0L
                        BlueOceanCoreRuntime.withInteractivePriority {
                            BlueOceanCoreRuntime.llamaBridge.generateStream(
                                prompt = currentPrompt,
                                maxTokens = 640,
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
                                            if (visible.isNotBlank()) responseView?.text = visible
                                        }
                                    }
                                }
                            }
                        }
                        val rawRound = acc.toString()
                        val toolCalls = ToolCallEngine.parseToolCalls(rawRound, maxCalls = 2)
                        if (toolCalls.isEmpty()) {
                            finalClean = ResponseCleaner.cleanForFinal(rawRound, thinkingPreOpened = false)
                            break
                        }
                        withContext(Dispatchers.Main.immediate) {
                            responseView?.text = "Running ${toolCalls.first().name}…"
                        }
                        val results = toolCalls.map {
                            ToolCallEngine.executeToolCall(it, BlueOceanCoreRuntime.searchEngine, SearchConfig(maxResults = 4))
                        }
                        val newSources = results.flatMap { it.sources }
                        if (newSources.isNotEmpty()) {
                            liveSources = (liveSources + newSources).distinctBy { it.url }.mapIndexed { i, s -> s.copy(index = i + 1) }
                            withContext(Dispatchers.Main.immediate) {
                                renderInlineSources(liveSources)
                            }
                        }
                        val proposedAct = results.firstNotNullOfOrNull { it.proposedScreenAction }
                        if (proposedAct != null) {
                            withContext(Dispatchers.Main.immediate) {
                                proposeScreenAction(proposedAct, describeScreenAction(proposedAct))
                            }
                        }
                        val turnEnd = if (overlayTemplate == ChatTemplate.LLAMA3) "<|eot_id|>" else "<|im_end|>\n"
                        val nextStart = if (overlayTemplate == ChatTemplate.LLAMA3) "<|start_header_id|>assistant<|end_header_id|>\n\n" else "<|im_start|>assistant\n<think>\n</think>\n"
                        currentPrompt = currentPrompt + rawRound + turnEnd +
                            ToolCallEngine.formatToolResponsesTurn(results, overlayTemplate) + nextStart
                    }
                }.onFailure { err ->
                    withContext(Dispatchers.Main.immediate) {
                        responseView?.text = "Open BlueOcean once to finish loading the local model (${err.message})."
                    }
                }
            }

            if (finalClean.isNotBlank()) {
                lastFinalAnswer = finalClean
                responseView?.text = finalClean
                copyBtn?.visibility = View.VISIBLE
            }
        }
    }

    private fun extractAssistStructureText(
        structure: AssistStructure,
        maxChars: Int,
        boxesOut: MutableList<ScreenNodeBox>
    ): String {
        val sb = StringBuilder()
        val pkg = structure.activityComponent?.packageName.orEmpty()
        if (pkg.isNotBlank()) sb.append("App: ").append(pkg).append("\n")
        for (i in 0 until structure.windowNodeCount) {
            if (sb.length >= maxChars) break
            val win = structure.getWindowNodeAt(i)
            val title = win.title?.toString()?.trim().orEmpty()
            if (title.isNotBlank()) sb.append("Window: ").append(title).append("\n")
            traverseViewNode(win.rootViewNode, sb, maxChars, 0, 0, boxesOut)
        }
        return sb.toString().trim()
    }

    private fun traverseViewNode(
        node: AssistStructure.ViewNode?,
        sb: StringBuilder,
        maxChars: Int,
        offsetX: Int,
        offsetY: Int,
        boxesOut: MutableList<ScreenNodeBox>
    ) {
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

        val absLeft = offsetX + node.left
        val absTop = offsetY + node.top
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
            if (boxesOut.size < 200 && node.width > 0 && node.height > 0 && node.visibility == View.VISIBLE) {
                boxesOut += ScreenNodeBox(
                    text = label.take(150),
                    left = absLeft,
                    top = absTop,
                    right = absLeft + node.width,
                    bottom = absTop + node.height,
                    isClickable = node.isClickable,
                    isEditable = inputType != 0
                )
            }
        }
        val childBaseX = absLeft - node.scrollX
        val childBaseY = absTop - node.scrollY
        for (c in 0 until node.childCount) {
            if (sb.length >= maxChars) break
            traverseViewNode(node.getChildAt(c), sb, maxChars, childBaseX, childBaseY, boxesOut)
        }
    }
}
