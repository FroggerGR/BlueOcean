package com.blueocean.ai.assistant

import android.app.assist.AssistStructure
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import com.blueocean.ai.MainActivity
import com.blueocean.ai.R
import com.blueocean.ai.data.BlueOceanDb
import com.blueocean.ai.data.MemoryManager
import com.blueocean.ai.engine.BlueOceanCoreRuntime
import com.blueocean.ai.engine.ChatTemplate
import com.blueocean.ai.engine.PromptBuilder
import com.blueocean.ai.engine.RepetitionGuard
import com.blueocean.ai.engine.ResponseCleaner
import com.blueocean.ai.engine.SessionMode
import com.blueocean.ai.engine.ThinkingLevel
import com.blueocean.ai.engine.ToolCallEngine
import com.blueocean.ai.search.SearchConfig
import com.blueocean.ai.search.WebPhoto
import com.blueocean.ai.ui.components.WebPhotoLoader
import com.blueocean.ai.search.SearchDecision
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
import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.util.function.Consumer

/**
 * Android 15 Default Digital Assistant entry point (Settings -> Default apps -> Digital assistant app).
 */
class BlueOceanVoiceInteractionService : VoiceInteractionService() {
    companion object {
        @Volatile
        private var instanceRef: WeakReference<BlueOceanVoiceInteractionService>? = null

        fun requestAssistSession(): Boolean {
            val svc = instanceRef?.get() ?: return false
            return runCatching {
                svc.showSession(Bundle(), VoiceInteractionSession.SHOW_WITH_ASSIST)
                true
            }.getOrDefault(false)
        }
    }

    override fun onReady() {
        super.onReady()
        instanceRef = WeakReference(this)
    }

    override fun onShutdown() {
        if (instanceRef?.get() === this) instanceRef = null
        super.onShutdown()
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
 * Creates the premium Gemini/Siri-style floating overlay session when the user holds the AI / power / home button.
 */
class BlueOceanSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession {
        return BlueOceanAssistantSession(this)
    }
}

/** ScrollView that properly caps its height while allowing internal scrolling of long answers. */
private class MaxHeightScrollView(context: Context, private val maxHeightPx: Int) : ScrollView(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val cappedSpec = MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
        super.onMeasure(widthMeasureSpec, cappedSpec)
    }
}

/**
 * Premium Gemini/Siri-style floating assistant overlay:
 * - Full-screen Android 14+ AGSL RuntimeShader luminous edge glow rendered OUTSIDE the card bounds
 * - Compact frosted-glass pill (~64dp core bar) with API 31+ cross-window blur + One UI fallback
 * - Spring entrance animation + subtle haptics + true touch passthrough above the capsule
 * - Circle to Search, Screen Analysis, Device Tools (photos, calendar, contacts, alarms), & Memories
 */
class BlueOceanAssistantSession(context: Context) : VoiceInteractionSession(context) {

    companion object {
        const val EXTRA_LAUNCH_VOICE_CALL = "blueocean_launch_voice_call"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var voiceEngine: VoiceEngine? = null
    private var db: BlueOceanDb? = null
    private var genJob: Job? = null
    private var photoLoadJob: Job? = null

    private var glowView: PelagicGlowView? = null
    private var sheetContainerView: FrameLayout? = null
    private var sheetGlassBg: GradientDrawable? = null
    private var circleOverlayView: CircleToSearchOverlayView? = null
    private var screenBadgeView: TextView? = null
    private var responseScrollBox: ScrollView? = null
    private var responseView: TextView? = null
    private var circlePreviewCard: LinearLayout? = null
    private var circleCropThumb: ImageView? = null
    private var circleExtractedTv: TextView? = null
    private var visualMatchBtn: Button? = null
    private var sourcesStripRow: LinearLayout? = null
    private var sourcesScroll: HorizontalScrollView? = null
    private var visualGalleryScroll: HorizontalScrollView? = null
    private var visualGalleryRow: LinearLayout? = null
    private var copyBtn: Button? = null
    private var inputField: EditText? = null
    private var actionConfirmRow: LinearLayout? = null
    private var confirmActionBtn: Button? = null

    private var blurEnabledListener: Consumer<Boolean>? = null

    private var capturedScreenContext: String = ""
    private var capturedAppLabel: String = ""
    private val capturedNodeBoxes = mutableListOf<ScreenNodeBox>()
    private var capturedScreenshot: Bitmap? = null
    private var lastCircledText: String = ""
    private var lastCroppedBitmap: Bitmap? = null
    private var pendingAction: ScreenAction? = null
    private var isDismissing: Boolean = false
    private var lastFinalAnswer: String = ""

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics
    ).toInt()

    override fun onCreate() {
        context.setTheme(R.style.Theme_BlueOcean_AssistantOverlay)
        super.onCreate()
        voiceEngine = VoiceEngine(context)
        db = BlueOceanDb(context.applicationContext)
    }

    private fun applyGlassTint(blurActive: Boolean) {
        // Real cross-window blur uses translucent frosted dark glass; fallback uses rich high-opacity obsidian
        val fill = if (blurActive) Color.parseColor("#B8061224") else Color.parseColor("#F0061224")
        val stroke = if (blurActive) Color.parseColor("#8038BDF8") else Color.parseColor("#6638BDF8")
        sheetGlassBg?.setColor(fill)
        sheetGlassBg?.setStroke(dp(1), stroke)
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
        glowView?.animate()?.alpha(0f)?.setDuration(150L)?.start()
        sheet.animate().cancel()
        sheet.animate()
            .translationY(dp(140).toFloat())
            .scaleX(0.95f)
            .scaleY(0.95f)
            .alpha(0f)
            .setDuration(170L)
            .setInterpolator(AccelerateInterpolator())
            .withEndAction {
                isDismissing = false
                finish()
            }
            .start()
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        isDismissing = false
        super.onShow(args, showFlags)
        val fromKeyguard = args?.getBoolean("from_keyguard", false) == true
        window?.window?.let { w ->
            w.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(w, false)
            w.addFlags(
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            )
            @Suppress("DEPRECATION")
            w.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
            if (fromKeyguard) {
                @Suppress("DEPRECATION")
                w.addFlags(WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
            }
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val wm = context.getSystemService(WindowManager::class.java)
                val blurSupported = wm?.isCrossWindowBlurEnabled == true
                applyGlassTint(blurSupported)
                if (blurSupported) {
                    w.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                    w.attributes = w.attributes.apply {
                        blurBehindRadius = 28
                    }
                }
                if (blurEnabledListener == null && wm != null) {
                    val listener = Consumer<Boolean> { enabled ->
                        sheetContainerView?.post { applyGlassTint(enabled) }
                    }
                    blurEnabledListener = listener
                    runCatching { wm.addCrossWindowBlurEnabledListener(listener) }
                }
            } else {
                applyGlassTint(false)
            }
        }

        glowView?.let { gv ->
            gv.alpha = 0f
            gv.visibility = View.VISIBLE
            gv.startAnimation()
            gv.animate().alpha(1f).setDuration(260L).start()
        }

        sheetContainerView?.let { sheet ->
            sheet.visibility = View.VISIBLE
            sheet.animate().cancel()
            sheet.translationY = dp(110).toFloat()
            sheet.scaleX = 0.94f
            sheet.scaleY = 0.94f
            sheet.alpha = 0f
            sheet.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            sheet.animate()
                .translationY(0f)
                .scaleX(1f)
                .scaleY(1f)
                .alpha(1f)
                .setDuration(280L)
                .setInterpolator(OvershootInterpolator(0.75f))
                .start()
        }

        if (capturedScreenContext.isBlank() && ScreenInteractionBridge.isConnected()) {
            capturedScreenContext = ScreenInteractionBridge.readActiveScreenSummary(2400)
            updateScreenBadge()
        }
    }

    override fun onComputeInsets(outInsets: Insets) {
        super.onComputeInsets(outInsets)
        if (circleOverlayView?.visibility == View.VISIBLE) {
            outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_FRAME
            return
        }
        val sheet = sheetContainerView ?: return
        if (sheet.visibility == View.VISIBLE && sheet.width > 0 && sheet.height > 0) {
            val loc = IntArray(2)
            sheet.getLocationInWindow(loc)
            outInsets.touchableRegion.set(
                Rect(loc[0], loc[1], loc[0] + sheet.width, loc[1] + sheet.height)
            )
            outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_REGION
        }
    }

    override fun onHide() {
        sheetContainerView?.animate()?.cancel()
        glowView?.animate()?.cancel()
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
        circleOverlayView?.setScreenshot(null)
        lastCircledText = ""
        lastCroppedBitmap = null
        pendingAction = null
        lastFinalAnswer = ""
        actionConfirmRow?.visibility = View.GONE
        sourcesScroll?.visibility = View.GONE
        visualGalleryScroll?.visibility = View.GONE
        copyBtn?.visibility = View.GONE
        circlePreviewCard?.visibility = View.GONE
        responseScrollBox?.visibility = View.GONE
        super.onHide()
    }

    override fun onDestroy() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            blurEnabledListener?.let { listener ->
                runCatching {
                    context.getSystemService(WindowManager::class.java)
                        ?.removeCrossWindowBlurEnabledListener(listener)
                }
            }
            blurEnabledListener = null
        }
        sheetContainerView?.animate()?.cancel()
        glowView?.stopAnimation()
        mainHandler.removeCallbacksAndMessages(null)
        photoLoadJob?.cancel()
        photoLoadJob = null
        if (genJob?.isActive == true) {
            BlueOceanCoreRuntime.llamaBridge.cancel()
        }
        genJob?.cancel()
        voiceEngine?.release()
        voiceEngine = null
        runCatching { db?.close() }
        db = null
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
            capturedAppLabel.isNotBlank() -> capturedAppLabel.replaceFirstChar { it.uppercase() }
            capturedScreenContext.isNotBlank() -> "Screen ready"
            else -> "Ready"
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
        }

        // Full-screen Gemini/Siri luminous perimeter glow rendered OUTSIDE the floating capsule
        val pelagic = PelagicGlowView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            isClickable = false
            isFocusable = false
        }
        glowView = pelagic
        root.addView(pelagic)

        // Full-screen Circle to Search canvas (shown on demand)
        val circleOverlay = CircleToSearchOverlayView(
            context = context,
            onRegionSelected = { rect, cropped -> handleCircleToSearchRegion(rect, cropped) },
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

        // Sleek frosted-glass floating capsule (Gemini / Apple Intelligence style)
        val glassBg = GradientDrawable().apply {
            setColor(Color.parseColor("#E6061224"))
            cornerRadius = dp(28).toFloat()
            setStroke(dp(1), Color.parseColor("#7338BDF8"))
        }
        sheetGlassBg = glassBg

        val sheetContainer = FrameLayout(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            ).apply {
                setMargins(dp(14), 0, dp(14), dp(14))
            }
            background = glassBg
            elevation = dp(14).toFloat()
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
            val lp = view.layoutParams as? FrameLayout.LayoutParams
            val targetBottom = bars.bottom + dp(14)
            if (lp != null && lp.bottomMargin != targetBottom) {
                lp.bottomMargin = targetBottom
                view.requestLayout()
            }
            insets
        }

        val contentCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }

        // Top compact header strip: glowing dot + active app context + close button
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val statusDot = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#38BDF8"))
            }
        }
        topRow.addView(statusDot)

        val badge = TextView(context).apply {
            text = "BlueOcean Assistant"
            setTextColor(Color.parseColor("#BAE6FD"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        screenBadgeView = badge
        topRow.addView(badge)

        topRow.addView(makeIconCircleButton(android.R.drawable.ic_menu_close_clear_cancel, "#1AFFFFFF", "#94A3B8") {
            dismissWithAnimation()
        }.apply { (layoutParams as? LinearLayout.LayoutParams)?.marginStart = dp(6) })

        contentCol.addView(topRow)

        // Scrollable action strip: guarantees Circle to Search, Screen, Live Call, Open App never squeeze or clip
        val actionChipsScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val actionChipsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        actionChipsRow.addView(makeGlassChip("◎ Circle to Search", "#2E38BDF8", "#E0F2FE") {
            startCircleToSearchMode()
        })
        actionChipsRow.addView(makeGlassChip("Analyze Screen", "#1FFFFFFF", "#E2E8F0") {
            runAssistantQuery("Analyze what is on my screen right now and summarize the key points.")
        }.apply { (layoutParams as? LinearLayout.LayoutParams)?.marginStart = dp(6) })
        actionChipsRow.addView(makeGlassChip("Live Voice Call", "#330284C7", "#BAE6FD") {
            val intent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(EXTRA_LAUNCH_VOICE_CALL, true)
            }
            context.startActivity(intent)
            finish()
        }.apply { (layoutParams as? LinearLayout.LayoutParams)?.marginStart = dp(6) })
        actionChipsRow.addView(makeGlassChip("Open App", "#1FFFFFFF", "#CBD5E1") {
            val intent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            context.startActivity(intent)
            finish()
        }.apply { (layoutParams as? LinearLayout.LayoutParams)?.marginStart = dp(6) })
        actionChipsScroll.addView(actionChipsRow)
        contentCol.addView(actionChipsScroll)

        // Circle-to-Search preview card (hidden until user circles something)
        val circleCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#880A1C38"))
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), Color.parseColor("#4438BDF8"))
            }
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val circleTop = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val thumb = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(54), dp(54)).apply {
                marginEnd = dp(10)
            }
        }
        circleCropThumb = thumb
        circleTop.addView(thumb)
        val extractedTv = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setTextIsSelectable(true)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        circleExtractedTv = extractedTv
        circleTop.addView(extractedTv)
        circleCard.addView(circleTop)

        val circleActions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        circleActions.addView(makeGlassChip("Explain", "#330284C7", "#E0F2FE") {
            val q = if (lastCircledText.isNotBlank()) {
                "Explain what the user circled on screen: \"$lastCircledText\""
            } else {
                "Explain what is on the circled part of the screen."
            }
            runAssistantQuery(q, forceWebSearch = lastCircledText.isNotBlank(), explicitSearchQuery = lastCircledText.ifBlank { null })
        })

        val visualBtn = makeGlassChip("Exact Match", "#261E3A8A", "#BAE6FD") {
            runInOverlayExactVisualMatch()
        }.apply {
            (layoutParams as? LinearLayout.LayoutParams)?.marginStart = dp(6)
        }
        visualMatchBtn = visualBtn
        circleActions.addView(visualBtn)

        circleActions.addView(makeGlassChip("Share", "#1A1E293B", "#94A3B8") {
            shareCropForVisualMatch()
        }.apply {
            (layoutParams as? LinearLayout.LayoutParams)?.marginStart = dp(6)
        })

        circleActions.addView(makeGlassChip("Copy", "#1FFFFFFF", "#E2E8F0") {
            if (lastCircledText.isNotBlank()) {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Circled Text", lastCircledText))
                Toast.makeText(context, "Copied circled text", Toast.LENGTH_SHORT).show()
            }
        }.apply {
            (layoutParams as? LinearLayout.LayoutParams)?.marginStart = dp(6)
        })
        circleCard.addView(circleActions)
        circlePreviewCard = circleCard
        contentCol.addView(circleCard)

        // Response ScrollView: properly capped via MaxHeightScrollView so long answers scroll smoothly
        val maxRespHeight = (context.resources.displayMetrics.heightPixels * 0.42f).toInt().coerceIn(dp(150), dp(320))
        val scrollBox = MaxHeightScrollView(context, maxRespHeight).apply {
            visibility = View.GONE
            isVerticalScrollBarEnabled = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val respTv = TextView(context).apply {
            setTextColor(Color.parseColor("#F1F5F9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setLineSpacing(dp(3).toFloat(), 1.0f)
            setTextIsSelectable(true)
            setPadding(dp(2), dp(2), dp(2), dp(4))
        }
        responseView = respTv
        scrollBox.addView(respTv)
        responseScrollBox = scrollBox
        contentCol.addView(scrollBox)

        // Inline visual match photo gallery strip (failed/blocked images omitted completely)
        val visualHScroll = HorizontalScrollView(context).apply {
            visibility = View.GONE
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val visRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        visualGalleryRow = visRow
        visualHScroll.addView(visRow)
        visualGalleryScroll = visualHScroll
        contentCol.addView(visualHScroll)

        // Inline clickable Web Sources strip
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

        val copyResponseBtn = makeGlassChip("Copy Answer", "#1FFFFFFF", "#CBD5E1") {
            if (lastFinalAnswer.isNotBlank()) {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Answer", lastFinalAnswer))
                Toast.makeText(context, "Copied answer", Toast.LENGTH_SHORT).show()
            }
        }.apply {
            visibility = View.GONE
            (layoutParams as? LinearLayout.LayoutParams)?.topMargin = dp(6)
        }
        copyBtn = copyResponseBtn
        contentCol.addView(copyResponseBtn)

        // User-confirmed screen action bar
        val confirmRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val execBtn = makeGlassChip("Confirm Action", "#CC0284C7", "#FFFFFF") {
            val act = pendingAction ?: return@makeGlassChip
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

        confirmRow.addView(makeGlassChip("Cancel", "#26FFFFFF", "#CBD5E1") {
            pendingAction = null
            confirmRow.visibility = View.GONE
        }.apply {
            (layoutParams as? LinearLayout.LayoutParams)?.marginStart = dp(8)
        })
        actionConfirmRow = confirmRow
        contentCol.addView(confirmRow)

        // Sleek Gemini/Siri floating glass input pill (~48dp inner height)
        val inputRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#800C1A33"))
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), Color.parseColor("#5538BDF8"))
            }
            setPadding(dp(16), dp(4), dp(6), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

        val edit = EditText(context).apply {
            hint = "Ask anything…"
            setHintTextColor(Color.parseColor("#94A3B8"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            background = null
            maxLines = 3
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

        inputRow.addView(makeIconCircleButton(android.R.drawable.ic_btn_speak_now, "#331D4ED8", "#7DD3FC") {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            voiceEngine?.startListening(
                onPartial = { partial -> edit.setText(partial) },
                onFinal = { finalText ->
                    edit.setText("")
                    runAssistantQuery(finalText)
                }
            )
        })

        inputRow.addView(makeIconCircleButton(android.R.drawable.ic_menu_send, "#CC0EA5E9", "#FFFFFF") {
            val q = edit.text.toString().trim()
            if (q.isNotEmpty()) {
                it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                edit.setText("")
                runAssistantQuery(q)
            }
        }.apply {
            (layoutParams as? LinearLayout.LayoutParams)?.marginStart = dp(6)
        })

        contentCol.addView(inputRow)
        sheetContainer.addView(contentCol)
        root.addView(sheetContainer)
        root.addView(circleOverlay)
        return root
    }

    private fun startCircleToSearchMode() {
        sheetContainerView?.visibility = View.GONE
        val existingBmp = capturedScreenshot
        if (existingBmp != null) {
            circleOverlayView?.apply {
                setScreenshot(existingBmp)
                resetSelection()
                visibility = View.VISIBLE
            }
            return
        }
        ScreenInteractionBridge.captureScreenBitmap { bmp ->
            if (bmp != null) {
                capturedScreenshot = bmp
            }
            circleOverlayView?.apply {
                setScreenshot(capturedScreenshot)
                resetSelection()
                visibility = View.VISIBLE
            }
        }
    }

    private fun handleCircleToSearchRegion(region: RectF, cropped: Bitmap?) {
        circleOverlayView?.visibility = View.GONE
        sheetContainerView?.visibility = View.VISIBLE
        lastCroppedBitmap = cropped
        val extracted = ScreenInteractionBridge.extractTextInRegion(region, capturedNodeBoxes)
        lastCircledText = extracted

        circlePreviewCard?.visibility = View.VISIBLE
        if (cropped != null) {
            circleCropThumb?.setImageBitmap(cropped)
            circleCropThumb?.visibility = View.VISIBLE
            visualMatchBtn?.visibility = View.VISIBLE
        } else {
            circleCropThumb?.visibility = View.GONE
            visualMatchBtn?.visibility = View.GONE
        }

        if (extracted.isNotBlank()) {
            circleExtractedTv?.text = extracted
            screenBadgeView?.text = "“${extracted.take(24)}”"
            sourcesScroll?.visibility = View.GONE
        visualGalleryScroll?.visibility = View.GONE
            responseScrollBox?.visibility = View.VISIBLE
            responseView?.text = "Searching live web for “${extracted.take(40)}”…"
            genJob?.cancel()
            genJob = scope.launch {
                val outcome = withContext(Dispatchers.IO) {
                    runCatching {
                        BlueOceanCoreRuntime.searchEngine.searchAndFetch(
                            query = extracted,
                            config = SearchConfig(maxResults = 5),
                            prePlanned = true,
                            isPhotoOverride = true
                        )
                    }.getOrNull()
                }
                if (outcome == null) {
                    responseView?.text = "Unable to reach live web search right now. Tap Explain for offline analysis."
                    return@launch
                }
                if (outcome.photos.isNotEmpty()) {
                    renderInlinePhotos(outcome.photos)
                }
                if (outcome.sources.isNotEmpty()) {
                    renderInlineSources(outcome.sources)
                    responseView?.text = outcome.sources.take(3).joinToString("\n\n") { s ->
                        "${s.title}\n${s.domain} · ${s.snippet.take(140)}"
                    }
                } else {
                    responseView?.text = "No web matches found for “${extracted.take(40)}”. Tap Explain or Visual Match."
                }
            }
        } else if (cropped != null) {
            circleExtractedTv?.text = "Scanning selected region with on-device vision…"
            responseScrollBox?.visibility = View.GONE
            genJob?.cancel()
            genJob = scope.launch {
                val (ocrText, labels) = DeviceToolsEngine.extractVisualSearchSignals(cropped)
                val cleanOcr = ocrText.replace("\n", " ").trim()
                if (cleanOcr.isNotBlank()) {
                    lastCircledText = cleanOcr
                    circleExtractedTv?.text = cleanOcr.take(120)
                    screenBadgeView?.text = "“${cleanOcr.take(24)}”"
                } else if (labels.isNotEmpty()) {
                    lastCircledText = labels.take(4).joinToString(", ")
                    circleExtractedTv?.text = "Detected: ${labels.take(4).joinToString(", ")}"
                } else {
                    circleExtractedTv?.text = "Visual region selected — tap Visual Match or Explain."
                }
            }
        } else {
            circleExtractedTv?.text = "No text detected in selection. Tap Visual Match or type a query below."
            responseScrollBox?.visibility = View.GONE
        }
    }

    private fun runInOverlayExactVisualMatch() {
        val bmp = lastCroppedBitmap ?: run {
            Toast.makeText(context, "No cropped image available", Toast.LENGTH_SHORT).show()
            return
        }
        sourcesScroll?.visibility = View.GONE
        visualGalleryScroll?.visibility = View.GONE
        responseScrollBox?.visibility = View.VISIBLE
        responseView?.text = "Analyzing visual region on-device (OCR + Object Vision)…"
        genJob?.cancel()
        genJob = scope.launch {
            val (ocrText, labels) = DeviceToolsEngine.extractVisualSearchSignals(bmp)
            val combinedText = listOf(lastCircledText.trim(), ocrText.replace("\n", " ").trim())
                .filter { it.isNotBlank() }
                .distinct()
                .joinToString(" ")
                .take(120)
            val visualLabels = labels.take(3).joinToString(" ")
            val searchQuery = when {
                combinedText.isNotBlank() && visualLabels.isNotBlank() -> "$combinedText $visualLabels".take(140)
                combinedText.isNotBlank() -> combinedText
                visualLabels.isNotBlank() -> visualLabels
                else -> ""
            }.trim()

            if (searchQuery.isBlank()) {
                responseView?.text = "Couldn't detect text or recognizable objects in this crop. Try circling a slightly wider area or tap Share."
                return@launch
            }

            circleExtractedTv?.text = buildString {
                if (combinedText.isNotBlank()) append(combinedText.take(90))
                if (labels.isNotEmpty()) {
                    if (isNotEmpty()) append(" · ")
                    append("Detected: ${labels.take(4).joinToString(", ")}")
                }
            }
            screenBadgeView?.text = "Match: ${searchQuery.take(22)}"
            responseView?.text = "Searching exact visual matches for “${searchQuery.take(50)}”…"

            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    BlueOceanCoreRuntime.searchEngine.searchAndFetch(
                        query = searchQuery,
                        config = SearchConfig(maxResults = 6),
                        prePlanned = true,
                        isPhotoOverride = true
                    )
                }.getOrNull()
            }

            if (outcome == null) {
                responseView?.text = buildString {
                    append("On-Device Visual Analysis (Offline):\n")
                    if (labels.isNotEmpty()) append("Objects: ${labels.joinToString(", ")}\n")
                    if (combinedText.isNotBlank()) append("Text: $combinedText\n")
                    append("\nLive web search is offline right now. Tap Explain for offline AI analysis.")
                }
                return@launch
            }

            if (outcome.photos.isNotEmpty()) {
                renderInlinePhotos(outcome.photos)
            }
            if (outcome.sources.isNotEmpty()) {
                renderInlineSources(outcome.sources)
                val matchedSummary = buildString {
                    if (labels.isNotEmpty()) {
                        append("Detected: ${labels.take(4).joinToString(", ")}\n\n")
                    }
                    outcome.sources.take(4).forEachIndexed { idx, src ->
                        append("${idx + 1}. ${src.title}\n${src.domain} · ${src.snippet.take(150)}\n\n")
                    }
                    // Matched visual images are rendered directly in visualGalleryScroll above (broken URLs omitted).
                }.trim()
                lastFinalAnswer = matchedSummary
                responseView?.text = matchedSummary
                copyBtn?.visibility = View.VISIBLE
            } else {
                responseView?.text = buildString {
                    append("Visual analysis complete:\n")
                    if (labels.isNotEmpty()) append("Objects: ${labels.joinToString(", ")}\n")
                    if (combinedText.isNotBlank()) append("Text: $combinedText\n")
                    append("\nNo exact web results matched. Tap Explain for AI help or Share to send to another app.")
                }
            }
        }
    }

    private fun shareCropForVisualMatch() {
        val bmp = lastCroppedBitmap ?: run {
            Toast.makeText(context, "No cropped image available", Toast.LENGTH_SHORT).show()
            return
        }
        runCatching {
            val dir = File(context.filesDir, "artifacts").apply { mkdirs() }
            val outFile = File(dir, "circle_search_crop.png")
            FileOutputStream(outFile).use { fos ->
                bmp.compress(Bitmap.CompressFormat.PNG, 95, fos)
            }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "image/png"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(Intent.createChooser(share, "Visual Search with…").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            finish()
        }.onFailure { err ->
            Toast.makeText(context, "Could not share image: ${err.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun renderInlinePhotos(photos: List<WebPhoto>) {
        photoLoadJob?.cancel()
        photoLoadJob = null
        val row = visualGalleryRow ?: return
        val scroll = visualGalleryScroll ?: return
        row.removeAllViews()
        scroll.visibility = View.GONE
        if (photos.isEmpty()) return

        photoLoadJob = scope.launch {
            photos.take(6).forEach { photo ->
                val bmp = WebPhotoLoader.loadBitmap(context, photo.imageUrl, photo.sourceDomain, maxWidthPx = 640)
                // If an image fails to load or is blocked on the web, omit it completely — never show a text fallback.
                if (bmp == null) return@forEach
                val card = ImageView(context).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    setImageBitmap(bmp)
                    clipToOutline = true
                    outlineProvider = object : android.view.ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: android.graphics.Outline) {
                            outline.setRoundRect(0, 0, view.width, view.height, dp(12).toFloat())
                        }
                    }
                    layoutParams = LinearLayout.LayoutParams(dp(140), dp(96)).apply {
                        marginEnd = dp(8)
                    }
                    setOnClickListener {
                        val targetUrl = photo.sourceUrl.ifBlank { photo.imageUrl }
                        if (targetUrl.startsWith("https://")) {
                            runCatching {
                                context.startActivity(
                                    Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl))
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                        }
                    }
                }
                row.addView(card)
                scroll.visibility = View.VISIBLE
            }
        }
    }

    private fun renderInlineSources(sources: List<WebSource>) {
        val row = sourcesStripRow ?: return
        row.removeAllViews()
        if (sources.isEmpty()) {
            sourcesScroll?.visibility = View.GONE
        visualGalleryScroll?.visibility = View.GONE
            return
        }
        sourcesScroll?.visibility = View.VISIBLE
        sources.take(5).forEachIndexed { idx, src ->
            val chip = makeGlassChip("${src.domain.take(16)} · ${src.title.take(20)}", "#260F294A", "#BAE6FD") {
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

    private fun makeGlassChip(label: String, hexBg: String, hexText: String, onClick: () -> Unit): Button {
        return Button(context).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.parseColor(hexText))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(hexBg))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.parseColor("#26FFFFFF"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { onClick() }
        }
    }

    private fun makeIconCircleButton(iconRes: Int, hexBg: String, hexTint: String, onClick: (View) -> Unit): ImageButton {
        return ImageButton(context).apply {
            setImageResource(iconRes)
            setColorFilter(Color.parseColor(hexTint))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor(hexBg))
            }
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
            setOnClickListener { onClick(it) }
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
        is ScreenAction.ClickNode -> "Tap item #${action.nodeId}"
        ScreenAction.ReadScreen -> "Read screen"
        is ScreenAction.InspectScreenImage -> if (action.nodeId != null) "Inspect image #${action.nodeId}" else "Inspect screen image"
    }

    private fun proposeScreenAction(action: ScreenAction, description: String) {
        pendingAction = action
        confirmActionBtn?.text = "Confirm: $description"
        actionConfirmRow?.visibility = View.VISIBLE
        responseScrollBox?.visibility = View.VISIBLE
        responseView?.text = "Ready to $description. Tap Confirm to execute on the active screen."
    }

    private fun runAssistantQuery(
        query: String,
        forceWebSearch: Boolean = false,
        explicitSearchQuery: String? = null
    ) {
        genJob?.cancel()
        actionConfirmRow?.visibility = View.GONE
        sourcesScroll?.visibility = View.GONE
        visualGalleryScroll?.visibility = View.GONE
        copyBtn?.visibility = View.GONE
        lastFinalAnswer = ""
        responseScrollBox?.visibility = View.VISIBLE
        responseView?.text = if (forceWebSearch) "Searching live web…" else "Thinking…"

        genJob = scope.launch {
            var usedMemoryIds: List<Long> = emptyList()
            val prefs = context.getSharedPreferences("blueocean_core_prefs", Context.MODE_PRIVATE)
            val customPersona = prefs.getString("custom_persona", "").orEmpty()
            val memoryEnabled = prefs.getBoolean("memory_enabled", true)

            var screenCtx = ""
            var liveSources = emptyList<WebSource>()
            var sourcesBlock = ""
            var memoriesBlock = ""
            withContext(Dispatchers.IO) {
                runCatching { BlueOceanCoreRuntime.ensureModelLoaded(context, interactive = true) }
                screenCtx = capturedScreenContext.ifBlank {
                    ScreenInteractionBridge.readActiveScreenSummary(2400)
                }
                val searchNeed = WebSearchEngine.classifySearchNeed(query)
                if (forceWebSearch || searchNeed == SearchDecision.AUTO_SEARCH) {
                    val searchQ = explicitSearchQuery ?: WebSearchEngine.extractSearchKeywords(query).ifBlank { query }
                    val outcome = BlueOceanCoreRuntime.searchEngine.searchAndFetch(searchQ, SearchConfig(maxResults = 4), prePlanned = true)
                    liveSources = outcome.sources
                    if (liveSources.isNotEmpty()) {
                        sourcesBlock = liveSources.joinToString("\n\n") { s ->
                            "[${s.index}] ${s.title} (${s.domain})\n${s.fullText.ifBlank { s.snippet }.take(450)}"
                        }
                    }
                }
                if (memoryEnabled) {
                    val database = db
                    if (database != null) {
                        val all = database.listMemories()
                        val (block, usedIds) = MemoryManager.buildMemoriesPromptBlock(all, query, BlueOceanCoreRuntime.loadedContextTokens)
                        usedMemoryIds = usedIds
                        memoriesBlock = block
                    }
                }
            }
            if (liveSources.isNotEmpty()) {
                renderInlineSources(liveSources)
            }

            val overlayTemplate = PromptBuilder.chatTemplateForModel(BlueOceanCoreRuntime.loadedModelId)
            val allowTools = true
            var currentPrompt = PromptBuilder.buildChatPrompt(
                userQuery = query,
                thinkingLevel = ThinkingLevel.LOW,
                sessionMode = SessionMode.CHAT,
                sourcesBlock = sourcesBlock,
                screenContext = screenCtx,
                chatTemplate = overlayTemplate,
                enableTools = allowTools,
                includeScreenTools = true,
                customPersona = customPersona,
                memoriesBlock = memoriesBlock
            )

            var finalClean = ""
            var lastToolSummary = ""
            withContext(Dispatchers.IO) {
                runCatching {
                    BlueOceanCoreRuntime.ensureModelLoaded(context, interactive = true)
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
                                    BlueOceanCoreRuntime.markOpenClInferenceSucceeded()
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
                        val toolCalls = if (allowTools) ToolCallEngine.parseToolCalls(rawRound, maxCalls = 3) else emptyList()
                        if (toolCalls.isEmpty()) {
                            finalClean = ResponseCleaner.cleanForFinal(rawRound, thinkingPreOpened = false)
                            break
                        }
                        withContext(Dispatchers.Main.immediate) {
                            responseView?.text = "Running ${toolCalls.joinToString(", ") { it.name }}…"
                        }
                        val results = toolCalls.map {
                            ToolCallEngine.executeToolCall(
                                call = it,
                                searchEngine = BlueOceanCoreRuntime.searchEngine,
                                searchConfig = SearchConfig(maxResults = 4),
                                context = context.applicationContext,
                                db = if (memoryEnabled) db else null
                            )
                        }
                        lastToolSummary = results.joinToString("\n") { it.resultSummary }.trim()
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
                        currentPrompt = com.blueocean.ai.engine.AgentTurnPipeline.appendToolContinuation(
                            currentPrompt = currentPrompt,
                            rawRound = rawRound,
                            results = results,
                            template = overlayTemplate
                        )
                    }
                    if (finalClean.isBlank()) {
                        val effectiveSources = if (liveSources.isNotEmpty()) {
                            liveSources.joinToString("\n\n") { s ->
                                "[${s.index}] ${s.title} (${s.domain})\n${s.fullText.ifBlank { s.snippet }.take(450)}"
                            }
                        } else sourcesBlock
                        val toolCtxNote = if (lastToolSummary.isNotBlank()) "\n\nRecent Tool Output:\n$lastToolSummary" else ""
                        val directPrompt = PromptBuilder.buildChatPrompt(
                            userQuery = query + toolCtxNote,
                            thinkingLevel = ThinkingLevel.OFF,
                            sessionMode = SessionMode.CHAT,
                            sourcesBlock = effectiveSources,
                            screenContext = screenCtx,
                            chatTemplate = overlayTemplate,
                            enableTools = false,
                            customPersona = customPersona,
                            memoriesBlock = memoriesBlock
                        )
                        val recoverAcc = StringBuilder()
                        BlueOceanCoreRuntime.withInteractivePriority {
                            BlueOceanCoreRuntime.llamaBridge.generateStream(
                                prompt = directPrompt,
                                maxTokens = 480,
                                temperature = ThinkingLevel.OFF.temperature,
                                topP = ThinkingLevel.OFF.topP,
                                topK = ThinkingLevel.OFF.topK
                            ).collect { ev ->
                                if (ev.piece.isNotEmpty()) {
                                    BlueOceanCoreRuntime.markOpenClInferenceSucceeded()
                                    recoverAcc.append(ev.piece)
                                }
                            }
                        }
                        val recoverRaw = recoverAcc.toString()
                        finalClean = ResponseCleaner.cleanForFinal(recoverRaw, thinkingPreOpened = false)
                            .ifBlank { lastToolSummary }
                    }
                    if (usedMemoryIds.isNotEmpty()) {
                        runCatching { db?.recordMemoryUsage(usedMemoryIds) }
                    }
                }.onFailure { err ->
                    withContext(Dispatchers.Main.immediate) {
                        responseView?.text = "Open BlueOcean once to finish loading the local model (${err.message})."
                    }
                }
            }

            if (finalClean.isNotBlank()) {
                val verifiedOverlay = if (liveSources.isNotEmpty()) {
                    com.blueocean.ai.search.CitationVerifier.verify(finalClean, liveSources).sanitizedText
                } else {
                    finalClean
                }
                lastFinalAnswer = verifiedOverlay
                responseView?.text = verifiedOverlay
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
            traverseViewNode(win.rootViewNode, sb, maxChars, win.left, win.top, boxesOut)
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
