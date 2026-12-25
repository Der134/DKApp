package com.dkapp.overlay

import android.annotation.SuppressLint
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import com.dkapp.data.db.AudioSources
import com.dkapp.data.prefs.AppPreferences
import com.dkapp.data.prefs.AppSettings
import com.dkapp.mt.SpokenLanguage
import com.dkapp.mt.TrilingualLanguageRouter
import com.dkapp.session.DailySessionCoordinator
import com.dkapp.session.DailySessionDependenciesProvider
import com.dkapp.session.OverlaySubtitleState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * 纯原生 View 双态半透明后台悬浮字幕服务（零 ComposeView、零 RenderEffect 高斯模糊）：
 * 1. 展开操控卡态：顶栏（斜箭收起 + TT 内联设置 + 拖拽横条 + 右上三语胶囊）+ 中部白/灰流式字幕 +
 *    底栏（复制片段 + 星标 + 轻量提词 + 純白停止主圆钮），支持点卡片外自动收起；
 * 2. 4 行极简穿透条带态：隐藏外框与全部按钮，仅显示贴合字宽的 2 行原文 + 2 行译文独立圆角胶囊，
 *    挂载 `FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCHABLE` 实现 100% 点击穿透，配合防返回手势冲突的侧边把手与通知栏双通道唤醒；
 * 3. 动态焦点红线：默认全程锁定 `FLAG_NOT_FOCUSABLE`，仅展开「轻量提词输入条」时临时移除以呼起软键盘，
 *    发送/收起/返回立即恢复 `FLAG_NOT_FOCUSABLE`。
 */
class OverlaySubtitleService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var windowManager: WindowManager
    private var coordinator: DailySessionCoordinator? = null
    private var preferences: AppPreferences? = null

    private var collectJob: Job? = null
    private var settingsJob: Job? = null
    private var handleFadeJob: Job? = null
    private var copyFlashJob: Job? = null

    private var isExpanded = true
    private var isTtPanelOpen = false
    private var isLangPanelOpen = false
    private var isPromptPanelOpen = false
    private var isStoppingService = false

    private var lastLiveTargetForLcp = ""
    private var flashStatusText: String? = null
    private var latestState: OverlaySubtitleState = OverlaySubtitleState()
    private var latestSettings: AppSettings = AppSettings()

    // Window 1: 展开操控卡
    private var expandedRoot: FrameLayout? = null
    private lateinit var expandedCardBg: GradientDrawable
    private lateinit var expandedLp: WindowManager.LayoutParams
    private lateinit var langCapsuleBtn: TextView
    private lateinit var ttInlinePanel: LinearLayout
    private lateinit var langPickerPanel: LinearLayout
    private lateinit var sourceStreamTv: TextView
    private lateinit var targetStreamTv: TextView
    private lateinit var streamScroll: ScrollView
    private lateinit var microStatusTv: TextView
    private lateinit var promptInlinePanel: LinearLayout
    private lateinit var promptEditText: EditText
    private lateinit var promptTargetBtn: TextView
    private lateinit var promptOutputTv: TextView
    private lateinit var starBtn: GlyphCircleButton

    // TT 内联面板控件
    private lateinit var ttAlphaLabel: TextView
    private lateinit var ttAlphaSeek: SeekBar
    private lateinit var ttSideHandleSwitch: Switch
    private lateinit var ttFontRowLabel: TextView
    private lateinit var ttFontSmallBtn: TextView
    private lateinit var ttFontMedBtn: TextView
    private lateinit var ttFontLargeBtn: TextView
    private lateinit var ttModeRowLabel: TextView
    private lateinit var ttModeBiBtn: TextView
    private lateinit var ttModeTargetBtn: TextView
    private lateinit var ttHandleLabel: TextView
    private lateinit var ttSrcRowLabel: TextView
    private lateinit var ttSrcMicBtn: TextView
    private lateinit var ttSrcPlaybackBtn: TextView
    private lateinit var ttSrcCallBtn: TextView
    private lateinit var ttReturnBtn: TextView
    private lateinit var ttSeekFillDrawable: GradientDrawable
    private var ttWidthRowContainer: LinearLayout? = null
    private var ttWidthRowLabel: TextView? = null
    private var ttWidthStdBtn: TextView? = null
    private var ttWidthCinemaBtn: TextView? = null
    private var ttResetPosBtn: TextView? = null

    // 语言与提词内联面板动态文案引用
    private lateinit var langSrcRowLabel: TextView
    private lateinit var langTgtRowLabel: TextView
    private val langSrcBtns = linkedMapOf<SpokenLanguage, TextView>()
    private val langTgtBtns = linkedMapOf<SpokenLanguage, TextView>()
    private lateinit var langSwapBtn: TextView
    private lateinit var promptSendBtn: Button
    private lateinit var collapseTopBtn: GlyphCircleButton
    private lateinit var ttTopBtn: GlyphCircleButton
    private lateinit var copyBottomBtn: GlyphCircleButton
    private lateinit var promptBottomBtn: GlyphCircleButton
    private lateinit var stopBottomBtn: GlyphCircleButton

    // Window 2: 4 行极简穿透条带
    private var minimalRoot: FrameLayout? = null
    private lateinit var minimalPillView: RowPillTextView
    private lateinit var minimalLp: WindowManager.LayoutParams

    // Window 3: 侧边极细唤醒把手
    private var edgeHandleView: EdgeHandleView? = null
    private lateinit var edgeHandleLp: WindowManager.LayoutParams

    private val density by lazy { resources.displayMetrics.density }
    private fun dp(v: Int): Int = (v * density).toInt()
    private fun sp(v: Float): Float = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val provider = application as? DailySessionDependenciesProvider
        coordinator = provider?.dailySessionCoordinator
        preferences = provider?.appPreferences
        latestSettings = preferences?.current() ?: AppSettings()
        latestState = coordinator?.overlayState?.value ?: OverlaySubtitleState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val provider = application as? DailySessionDependenciesProvider
        if (provider?.isMicCaptureDisabled == true) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        val act = intent?.action
        if (act == ACTION_STOP_OVERLAY) {
            cleanupAndStopSelf()
            return START_NOT_STICKY
        }

        val wasCreated = ensureWindowsCreated()
        when (act) {
            ACTION_EXPAND -> setMode(expanded = true)
            ACTION_COLLAPSE -> setMode(expanded = false)
            ACTION_TOGGLE_EXPAND -> setMode(expanded = !isExpanded)
            ACTION_START_EXPANDED, null -> {
                if (!wasCreated) {
                    setMode(expanded = true)
                } else if (!isExpanded) {
                    setMode(expanded = true)
                }
            }
        }
        startObservers()
        return START_NOT_STICKY
    }

    private fun startObservers() {
        val coord = coordinator ?: return
        if (collectJob?.isActive != true) {
            collectJob = scope.launch {
                coord.overlayState.collectLatest { st ->
                    latestState = st
                    renderOverlayState(st)
                }
            }
        }
        val prefs = preferences
        if (prefs != null && settingsJob?.isActive != true) {
            settingsJob = scope.launch {
                prefs.settings.collectLatest { s ->
                    latestSettings = s
                    applyOverlayStyle(s)
                    renderOverlayState(latestState)
                }
            }
        }
    }

    private fun ensureWindowsCreated(): Boolean {
        if (expandedRoot != null) return true
        val safeBounds = readSafeOverlayBounds()
        val screenW = resources.displayMetrics.widthPixels
        val cardWidth = OverlayGeometryCalculator.resolveCardWidthPx(
            isTablet = isTabletDevice(),
            preset = latestSettings.overlayWidthPreset,
            safeBounds = safeBounds,
            screenWidthPx = screenW,
            density = density
        )

        buildExpandedCardWindow(cardWidth, safeBounds)
        buildMinimalStripWindow(cardWidth)
        buildEdgeHandleWindow(safeBounds.bottom)
        syncOverlayGeometry(resetToBottomCenter = false)

        applyOverlayStyle(latestSettings)
        renderOverlayState(latestState)
        return false
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (expandedRoot != null) {
            syncOverlayGeometry(resetToBottomCenter = false)
        }
    }

    private fun isTabletDevice(): Boolean =
        resources.configuration.smallestScreenWidthDp >= 600

    private fun isLandscapeNow(): Boolean {
        val dm = resources.displayMetrics
        return dm.widthPixels > dm.heightPixels
    }

    private fun readSafeOverlayBounds(): SafeOverlayBounds {
        val pad = dp(8)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = windowManager.currentWindowMetrics
            val b = metrics.bounds
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            SafeOverlayBounds(
                left = b.left + insets.left + pad,
                top = b.top + insets.top + pad,
                right = (b.right - insets.right - pad).coerceAtLeast(b.left + dp(280)),
                bottom = (b.bottom - insets.bottom - pad).coerceAtLeast(b.top + dp(280))
            )
        } else {
            val dm = resources.displayMetrics
            SafeOverlayBounds(
                left = pad,
                top = getStatusBarHeight() + pad,
                right = (dm.widthPixels - pad).coerceAtLeast(dp(280)),
                bottom = (dm.heightPixels - dp(48) - pad).coerceAtLeast(dp(320))
            )
        }
    }

    private fun estimatedExpandedHeightPx(): Int {
        val measured = expandedRoot?.height ?: 0
        return if (measured > dp(120)) measured else dp(280)
    }

    private fun syncOverlayGeometry(resetToBottomCenter: Boolean = false) {
        if (!::expandedLp.isInitialized || !::minimalLp.isInitialized) return
        val safeBounds = readSafeOverlayBounds()
        val dm = resources.displayMetrics
        val cardWidth = OverlayGeometryCalculator.resolveCardWidthPx(
            isTablet = isTabletDevice(),
            preset = latestSettings.overlayWidthPreset,
            safeBounds = safeBounds,
            screenWidthPx = dm.widthPixels,
            density = density
        )
        val estH = estimatedExpandedHeightPx()
        val isLand = isLandscapeNow()
        val (targetX, targetY) = if (resetToBottomCenter) {
            OverlayGeometryCalculator.computeBottomCenterPosition(
                cardWidthPx = cardWidth,
                estimatedCardHeightPx = estH,
                safeBounds = safeBounds,
                bottomMarginPx = dp(20)
            )
        } else {
            val savedX = if (isLand) latestSettings.overlayCardXLandscape else latestSettings.overlayCardXPortrait
            val savedY = if (isLand) latestSettings.overlayCardYLandscape else latestSettings.overlayCardYPortrait
            OverlayGeometryCalculator.resolveAndClampPosition(
                savedX = savedX,
                savedY = savedY,
                legacyY = latestSettings.overlayCardY,
                cardWidthPx = cardWidth,
                estimatedCardHeightPx = estH,
                safeBounds = safeBounds,
                bottomMarginPx = dp(20)
            )
        }

        expandedLp.gravity = Gravity.TOP or Gravity.LEFT
        expandedLp.width = cardWidth
        expandedLp.x = targetX
        expandedLp.y = targetY
        updateViewLayoutSafe(expandedRoot, expandedLp)

        minimalLp.gravity = Gravity.TOP or Gravity.LEFT
        minimalLp.width = cardWidth
        minimalLp.x = targetX
        minimalLp.y = targetY
        updateViewLayoutSafe(minimalRoot, minimalLp)

        if (::edgeHandleLp.isInitialized && edgeHandleView != null) {
            edgeHandleLp.y = edgeHandleLp.y.coerceIn(
                safeBounds.top + dp(40),
                (safeBounds.bottom - dp(100)).coerceAtLeast(safeBounds.top + dp(80))
            )
            updateViewLayoutSafe(edgeHandleView, edgeHandleLp)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildExpandedCardWindow(cardWidth: Int, safeBounds: SafeOverlayBounds) {
        val root = object : FrameLayout(this) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP && isPromptPanelOpen) {
                    closePromptPanel()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }
        expandedCardBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(28).toFloat()
            setColor(Color.argb(218, 19, 22, 25))
            setStroke(1, 0x14FFFFFF)
        }
        root.background = expandedCardBg
        root.setPadding(dp(16), dp(12), dp(16), dp(14))

        // 外点自动收起（FLAG_WATCH_OUTSIDE_TOUCH）
        root.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_OUTSIDE &&
                isExpanded && !isTtPanelOpen && !isLangPanelOpen && !isPromptPanelOpen
            ) {
                setMode(expanded = false)
                true
            } else {
                false
            }
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        // ---- 1. 顶栏：收起、TT、拖拽横条、语言胶囊 ----
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(38)
        }
        collapseTopBtn = GlyphCircleButton(this, GlyphKind.COLLAPSE, sizeDp = 34).apply {
            contentDescription = "收起为四行穿透条"
            setOnClickListener { setMode(expanded = false) }
        }
        ttTopBtn = GlyphCircleButton(this, GlyphKind.TT, sizeDp = 34).apply {
            contentDescription = "字幕设置"
            setOnClickListener {
                isTtPanelOpen = !isTtPanelOpen
                if (isTtPanelOpen) {
                    isLangPanelOpen = false
                    closePromptPanel()
                }
                updateSubPanelVisibility()
            }
        }
        val dragContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(34), 1f)
        }
        val dragPill = View(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(2).toFloat()
                setColor(0x66FFFFFF)
            }
            layoutParams = FrameLayout.LayoutParams(dp(42), dp(4), Gravity.CENTER)
        }
        dragContainer.addView(dragPill)
        attach2dDrag(
            target = dragContainer,
            onDragDelta = { dx, dy ->
                val bounds = readSafeOverlayBounds()
                val estH = estimatedExpandedHeightPx()
                val (cx, cy) = OverlayGeometryCalculator.clampPosition(
                    rawX = expandedLp.x + dx,
                    rawY = expandedLp.y + dy,
                    cardWidthPx = expandedLp.width,
                    estimatedCardHeightPx = estH,
                    safeBounds = bounds
                )
                expandedLp.x = cx
                expandedLp.y = cy
                updateViewLayoutSafe(expandedRoot, expandedLp)
                if (::minimalLp.isInitialized) {
                    minimalLp.x = cx
                    minimalLp.y = cy
                    minimalLp.width = expandedLp.width
                    updateViewLayoutSafe(minimalRoot, minimalLp)
                }
            },
            onRelease = {
                preferences?.setOverlayCardPosition(isLandscapeNow(), expandedLp.x, expandedLp.y)
                preferences?.setOverlayCardY(expandedLp.y)
            }
        )

        langCapsuleBtn = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = pillDrawable(0x2EFFFFFF, radiusDp = 16)
            setOnClickListener {
                isLangPanelOpen = !isLangPanelOpen
                if (isLangPanelOpen) {
                    isTtPanelOpen = false
                    closePromptPanel()
                }
                updateSubPanelVisibility()
            }
        }

        topBar.addView(collapseTopBtn)
        topBar.addView(spaceH(8))
        topBar.addView(ttTopBtn)
        topBar.addView(dragContainer)
        topBar.addView(langCapsuleBtn)
        container.addView(topBar)

        // ---- 2. 内联 TT 设置面板 ----
        ttInlinePanel = buildTtInlinePanel()
        ttInlinePanel.visibility = View.GONE
        container.addView(ttInlinePanel)

        // ---- 3. 内联语言对选择器 ----
        langPickerPanel = buildLangPickerPanel()
        langPickerPanel.visibility = View.GONE
        container.addView(langPickerPanel)

        // ---- 4. 中部双语流（纯白稳定前缀 + 半透明灰尾字） ----
        streamScroll = object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val maxH = MeasureSpec.makeMeasureSpec(dp(230), MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, maxH)
            }
        }.apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(10)
            }
        }
        val streamInner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        sourceStreamTv = TextView(this).apply {
            setTextColor(Color.WHITE)
            setLineSpacing(dp(2).toFloat(), 1.15f)
        }
        targetStreamTv = TextView(this).apply {
            setTextColor(Color.WHITE)
            setLineSpacing(dp(2).toFloat(), 1.15f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        streamInner.addView(sourceStreamTv)
        streamInner.addView(targetStreamTv)
        streamScroll.addView(streamInner)
        container.addView(streamScroll)

        // 右下极简状态角注（替代商业剩余时间水印）
        microStatusTv = TextView(this).apply {
            setTextColor(0x96FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        container.addView(microStatusTv)

        // ---- 5. 内联轻量提词输入框（仅展开时动态移除 FLAG_NOT_FOCUSABLE） ----
        promptInlinePanel = buildPromptInlinePanel()
        promptInlinePanel.visibility = View.GONE
        container.addView(promptInlinePanel)

        // ---- 6. 底栏：复制片段、重点星标、轻量提词 + 右侧純白停止主圆钮 ----
        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        copyBottomBtn = GlyphCircleButton(this, GlyphKind.COPY, sizeDp = 42).apply {
            contentDescription = "复制当前双语片段"
            setOnClickListener { copyCurrentSnippet() }
        }
        starBtn = GlyphCircleButton(this, GlyphKind.STAR, sizeDp = 42).apply {
            contentDescription = "星标重点"
            setOnClickListener { coordinator?.toggleStarred() }
        }
        promptBottomBtn = GlyphCircleButton(this, GlyphKind.PROMPT, sizeDp = 42).apply {
            contentDescription = "输入提词"
            setOnClickListener {
                if (isPromptPanelOpen) {
                    closePromptPanel()
                } else {
                    openPromptPanel()
                }
            }
        }
        stopBottomBtn = GlyphCircleButton(this, GlyphKind.STOP, sizeDp = 48).apply {
            contentDescription = "停止听译并归档"
            setOnClickListener {
                closePromptPanel()
                val coord = coordinator
                if (coord != null) {
                    if (coord.uiState.value.isMeetingUpgraded) {
                        coord.stopSessionAndRefineForReview { }
                    } else {
                        coord.stopSession()
                    }
                }
                cleanupAndStopSelf()
            }
        }

        bottomBar.addView(copyBottomBtn)
        bottomBar.addView(spaceH(10))
        bottomBar.addView(starBtn)
        bottomBar.addView(spaceH(10))
        bottomBar.addView(promptBottomBtn)
        bottomBar.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })
        bottomBar.addView(stopBottomBtn)
        container.addView(bottomBar)

        root.addView(container, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        expandedLp = WindowManager.LayoutParams(
            cardWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = safeBounds.left + ((safeBounds.width - cardWidth).coerceAtLeast(0) / 2)
            y = latestSettings.overlayCardY.coerceIn(safeBounds.top, (safeBounds.bottom - dp(240)).coerceAtLeast(safeBounds.top))
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }

        expandedRoot = root
        windowManager.addView(root, expandedLp)
    }

    private fun buildTtInlinePanel(): LinearLayout {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pillDrawable(0x0DFFFFFF, radiusDp = 20)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

        // 字号行
        val fontRow = addChipRow(panel, "字号") { ttFontRowLabel = it }
        ttFontSmallBtn = chipTextButton("小") { preferences?.setOverlayFontSizeSp(14) }
        ttFontMedBtn = chipTextButton("中") { preferences?.setOverlayFontSizeSp(16) }
        ttFontLargeBtn = chipTextButton("大") { preferences?.setOverlayFontSizeSp(19) }
        fontRow.addView(ttFontSmallBtn)
        fontRow.addView(spaceH(6))
        fontRow.addView(ttFontMedBtn)
        fontRow.addView(spaceH(6))
        fontRow.addView(ttFontLargeBtn)

        // 显示模式行
        val modeRow = addChipRow(panel, "显示", topMarginDp = 6) { ttModeRowLabel = it }
        ttModeBiBtn = chipTextButton("双语对照") { preferences?.setOverlayDisplayMode("BILINGUAL") }
        ttModeTargetBtn = chipTextButton("仅译文") { preferences?.setOverlayDisplayMode("TARGET_ONLY") }
        modeRow.addView(ttModeBiBtn)
        modeRow.addView(spaceH(6))
        modeRow.addView(ttModeTargetBtn)

        // 平板专属：宽度档位（520dp 标准 / 760dp 影院）与底部居中重置（手机端 < 600dp 严格隐藏保持零回归）
        val widthRowContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = if (isTabletDevice()) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        val widthTitleTv = TextView(this).apply {
            text = "幅面"
            setTextColor(0xAAFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(dp(44), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val widthScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            background = pillDrawable(0x0DFFFFFF, radiusDp = 12)
            setPadding(dp(3), dp(3), dp(3), dp(3))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val widthInner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val stdBtn = chipTextButton("标准 520dp") {
            preferences?.setOverlayWidthPreset(OverlayGeometryCalculator.PRESET_STANDARD)
        }
        val cinemaBtn = chipTextButton("影院 760dp") {
            preferences?.setOverlayWidthPreset(OverlayGeometryCalculator.PRESET_CINEMA)
        }
        val resetPosBtn = chipTextButton("底部居中") {
            preferences?.resetOverlayCardPosition(isLandscapeNow())
            syncOverlayGeometry(resetToBottomCenter = true)
        }
        widthInner.addView(stdBtn)
        widthInner.addView(spaceH(6))
        widthInner.addView(cinemaBtn)
        widthInner.addView(spaceH(6))
        widthInner.addView(resetPosBtn)
        widthScroll.addView(widthInner)
        widthRowContainer.addView(widthTitleTv)
        widthRowContainer.addView(widthScroll)
        panel.addView(widthRowContainer)
        ttWidthRowContainer = widthRowContainer
        ttWidthRowLabel = widthTitleTv
        ttWidthStdBtn = stdBtn
        ttWidthCinemaBtn = cinemaBtn
        ttResetPosBtn = resetPosBtn

        // 透明度滑条
        val alphaRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        ttAlphaLabel = TextView(this).apply {
            setTextColor(0xCCFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        ttAlphaSeek = SeekBar(this).apply {
            max = 27
            progress = (latestSettings.overlayAlphaPercent - 65).coerceIn(0, 27)
            splitTrack = false
            val bgTrack = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(1).toFloat()
                setSize(-1, dp(2))
                setColor(0x24FFFFFF)
            }
            ttSeekFillDrawable = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(1).toFloat()
                setSize(-1, dp(2))
                setColor(0xCCB2C0CC.toInt())
            }
            val clip = ClipDrawable(ttSeekFillDrawable, Gravity.START, ClipDrawable.HORIZONTAL)
            progressDrawable = LayerDrawable(arrayOf(bgTrack, clip)).apply {
                setId(0, android.R.id.background)
                setId(1, android.R.id.progress)
            }
            thumb = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setSize(dp(14), dp(14))
                setColor(Color.WHITE)
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) preferences?.setOverlayAlphaPercent(65 + progress)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        alphaRow.addView(ttAlphaLabel)
        alphaRow.addView(spaceH(8))
        alphaRow.addView(ttAlphaSeek)
        panel.addView(alphaRow)

        // 穿透侧边把手开关 + 回到主界面
        val handleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        ttHandleLabel = TextView(this).apply {
            text = "穿透态侧边唤醒把手"
            setTextColor(0xDDFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        ttSideHandleSwitch = Switch(this).apply {
            isChecked = latestSettings.overlaySideHandleEnabled
            setOnCheckedChangeListener { _, checked ->
                preferences?.setOverlaySideHandleEnabled(checked)
            }
        }
        handleRow.addView(ttHandleLabel)
        handleRow.addView(ttSideHandleSwitch)
        panel.addView(handleRow)

        // 音源切换行（麦克风 / 系统内录 / 免提通话）
        val srcRow = addChipRow(panel, "音源", topMarginDp = 6) { ttSrcRowLabel = it }
        ttSrcMicBtn = chipTextButton("麦克风") { coordinator?.switchAudioSource(AudioSources.MIC) }
        ttSrcPlaybackBtn = chipTextButton("系统内录") {
            setMode(expanded = false)
            coordinator?.switchAudioSource(AudioSources.PLAYBACK)
        }
        ttSrcCallBtn = chipTextButton("免提通话") { coordinator?.switchAudioSource(AudioSources.CALL_SPEAKER) }
        srcRow.addView(ttSrcMicBtn)
        srcRow.addView(spaceH(6))
        srcRow.addView(ttSrcPlaybackBtn)
        srcRow.addView(spaceH(6))
        srcRow.addView(ttSrcCallBtn)

        // 返回主界面快捷入口
        ttReturnBtn = TextView(this).apply {
            text = "打开主界面 · 无缝接管当前会话 ›"
            setTextColor(0xFFB2C0CC.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(dp(4), dp(8), dp(4), dp(2))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
            setOnClickListener { openMainActivitySeamless() }
        }
        panel.addView(ttReturnBtn)

        return panel
    }

    private fun buildLangPickerPanel(): LinearLayout {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pillDrawable(0x22FFFFFF, radiusDp = 14)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

        val srcRow = addChipRow(panel, "听写") { langSrcRowLabel = it }
        langSrcBtns.clear()
        listOf(
            SpokenLanguage.DA to "丹麦",
            SpokenLanguage.ZH_EN_AUTO to "中英",
            SpokenLanguage.ZH to "中文",
            SpokenLanguage.EN to "英语"
        ).forEach { (lang, label) ->
            val btn = chipTextButton(label) {
                coordinator?.setLanguagePair(lang, latestState.targetLang)
                isLangPanelOpen = false
                updateSubPanelVisibility()
            }
            langSrcBtns[lang] = btn
            srcRow.addView(btn)
            srcRow.addView(spaceH(6))
        }

        val tgtRow = addChipRow(panel, "译为", topMarginDp = 6) { langTgtRowLabel = it }
        langTgtBtns.clear()
        listOf(
            SpokenLanguage.ZH to "中文",
            SpokenLanguage.EN to "英语",
            SpokenLanguage.DA to "丹麦"
        ).forEach { (lang, label) ->
            val btn = chipTextButton(label) {
                coordinator?.setLanguagePair(latestState.sourceLang, lang)
                isLangPanelOpen = false
                updateSubPanelVisibility()
            }
            langTgtBtns[lang] = btn
            tgtRow.addView(btn)
            tgtRow.addView(spaceH(6))
        }
        langSwapBtn = chipTextButton("⇄ 互换") {
            val swappedSrc = when (latestState.targetLang) {
                SpokenLanguage.DA -> SpokenLanguage.DA
                SpokenLanguage.EN -> SpokenLanguage.EN
                else -> SpokenLanguage.ZH
            }
            val swappedTgt = when (latestState.sourceLang) {
                SpokenLanguage.DA -> SpokenLanguage.DA
                SpokenLanguage.EN -> SpokenLanguage.EN
                else -> SpokenLanguage.ZH
            }
            coordinator?.setLanguagePair(swappedSrc, swappedTgt)
            isLangPanelOpen = false
            updateSubPanelVisibility()
        }
        tgtRow.addView(langSwapBtn)

        return panel
    }

    private fun buildPromptInlinePanel(): LinearLayout {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pillDrawable(0x26FFFFFF, radiusDp = 14)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        promptEditText = EditText(this).apply {
            hint = "输入中文生成提词..."
            setHintTextColor(0x88FFFFFF.toInt())
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = pillDrawable(0x2E000000, radiusDp = 10)
            maxLines = 2
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    closePromptPanel()
                    true
                } else false
            }
        }
        promptTargetBtn = chipTextButton("→丹麦语") {
            val cur = coordinator?.uiState?.value?.promptSpeak?.targetLang ?: SpokenLanguage.DA
            val next = if (cur == SpokenLanguage.DA) SpokenLanguage.EN else SpokenLanguage.DA
            coordinator?.setPromptTargetLang(next)
            val isEn = isEnglishUi()
            promptTargetBtn.text = when {
                isEn && next == SpokenLanguage.EN -> "→ EN"
                isEn -> "→ DA"
                next == SpokenLanguage.EN -> "→英语"
                else -> "→丹麦语"
            }
        }
        promptSendBtn = Button(this).apply {
            text = "翻译"
            setTextColor(0xFF111316.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            background = pillDrawable(0xFFFFFFFF.toInt(), radiusDp = 10)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            minimumHeight = 0
            minHeight = dp(32)
            minimumWidth = 0
            minWidth = dp(52)
            setOnClickListener {
                val input = promptEditText.text?.toString()?.trim().orEmpty()
                if (input.isNotEmpty()) {
                    val coord = coordinator ?: return@setOnClickListener
                    val tgt = coord.uiState.value.promptSpeak.targetLang
                    coord.setPromptTargetLang(tgt)
                    coord.updatePromptChineseInput(input)
                    coord.translatePromptChineseToDanish()
                    hideKeyboard()
                }
            }
        }
        val closeBtn = TextView(this).apply {
            text = "✕"
            setTextColor(0xCCFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(8), dp(4), dp(4), dp(4))
            setOnClickListener { closePromptPanel() }
        }

        inputRow.addView(promptEditText)
        inputRow.addView(spaceH(6))
        inputRow.addView(promptTargetBtn)
        inputRow.addView(spaceH(6))
        inputRow.addView(promptSendBtn)
        inputRow.addView(closeBtn)
        panel.addView(inputRow)

        promptOutputTv = TextView(this).apply {
            setTextColor(0xFF93C5FD.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(4), dp(6), dp(4), dp(2))
            visibility = View.GONE
        }
        panel.addView(promptOutputTv)
        return panel
    }

    private fun buildMinimalStripWindow(stripWidth: Int) {
        val root = FrameLayout(this)
        minimalPillView = RowPillTextView(this)
        root.addView(
            minimalPillView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        minimalLp = WindowManager.LayoutParams(
            stripWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = expandedLp.x
            y = expandedLp.y
        }
        root.visibility = View.GONE
        minimalRoot = root
        windowManager.addView(root, minimalLp)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildEdgeHandleWindow(screenH: Int) {
        val handle = EdgeHandleView(this)
        val isLeft = latestSettings.overlayHandleSide.equals("LEFT", ignoreCase = true)
        edgeHandleLp = WindowManager.LayoutParams(
            dp(20),
            dp(64),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or (if (isLeft) Gravity.START else Gravity.END)
            x = 0
            y = latestSettings.overlayHandleY.coerceIn(dp(120), (screenH - dp(180)).coerceAtLeast(dp(200)))
        }

        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var downRawY = 0f
        var startY = 0
        var moved = false
        handle.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    wakeHandleOpacity()
                    downRawY = ev.rawY
                    startY = edgeHandleLp.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = ev.rawY - downRawY
                    if (!moved && abs(dy) > touchSlop) moved = true
                    if (moved) {
                        edgeHandleLp.y = (startY + dy.toInt()).coerceIn(dp(80), (screenH - dp(140)).coerceAtLeast(dp(160)))
                        updateViewLayoutSafe(edgeHandleView, edgeHandleLp)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (moved) {
                        val side = if (latestSettings.overlayHandleSide.equals("LEFT", ignoreCase = true)) "LEFT" else "RIGHT"
                        preferences?.setOverlayHandlePosition(side, edgeHandleLp.y)
                        scheduleHandleIdleFade()
                    } else if (ev.actionMasked == MotionEvent.ACTION_UP) {
                        v.performClick()
                        setMode(expanded = true)
                    }
                    true
                }
                else -> false
            }
        }

        handle.visibility = View.GONE
        edgeHandleView = handle
        windowManager.addView(handle, edgeHandleLp)
    }

    private fun setMode(expanded: Boolean) {
        isExpanded = expanded
        if (!expanded) {
            isTtPanelOpen = false
            isLangPanelOpen = false
            closePromptPanel()
            updateSubPanelVisibility()
            expandedRoot?.visibility = View.GONE
            minimalLp.gravity = Gravity.TOP or Gravity.LEFT
            minimalLp.width = expandedLp.width
            minimalLp.x = expandedLp.x
            minimalLp.y = expandedLp.y
            updateViewLayoutSafe(minimalRoot, minimalLp)
            minimalRoot?.visibility = View.VISIBLE
            updateEdgeHandleVisibility()
        } else {
            minimalRoot?.visibility = View.GONE
            edgeHandleView?.visibility = View.GONE
            handleFadeJob?.cancel()
            expandedRoot?.visibility = View.VISIBLE
        }
        renderOverlayState(latestState)
    }

    private fun updateEdgeHandleVisibility() {
        val showHandle = !isExpanded && latestSettings.overlaySideHandleEnabled
        edgeHandleView?.visibility = if (showHandle) View.VISIBLE else View.GONE
        if (showHandle) {
            wakeHandleOpacity()
            scheduleHandleIdleFade()
        } else {
            handleFadeJob?.cancel()
        }
    }

    private fun wakeHandleOpacity() {
        edgeHandleView?.animate()?.cancel()
        edgeHandleView?.alpha = 0.88f
    }

    private fun scheduleHandleIdleFade() {
        handleFadeJob?.cancel()
        handleFadeJob = scope.launch {
            delay(3_000L)
            if (!isExpanded && edgeHandleView?.visibility == View.VISIBLE) {
                edgeHandleView?.animate()?.alpha(0.26f)?.setDuration(350L)?.start()
            }
        }
    }

    private fun openPromptPanel() {
        isPromptPanelOpen = true
        isTtPanelOpen = false
        isLangPanelOpen = false
        updateSubPanelVisibility()
        val tgt = coordinator?.uiState?.value?.promptSpeak?.targetLang ?: SpokenLanguage.DA
        val isEn = isEnglishUi()
        promptTargetBtn.text = when {
            isEn && tgt == SpokenLanguage.EN -> "→ EN"
            isEn -> "→ DA"
            tgt == SpokenLanguage.EN -> "→英语"
            else -> "→丹麦语"
        }
        setCardFocusable(true)
        promptInlinePanel.post {
            promptEditText.requestFocus()
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(promptEditText, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun closePromptPanel() {
        if (!isPromptPanelOpen && ::promptInlinePanel.isInitialized && promptInlinePanel.visibility == View.GONE) {
            return
        }
        isPromptPanelOpen = false
        hideKeyboard()
        if (::promptInlinePanel.isInitialized) {
            promptInlinePanel.visibility = View.GONE
        }
        setCardFocusable(false)
    }

    private fun hideKeyboard() {
        if (::promptEditText.isInitialized) {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(promptEditText.windowToken, 0)
        }
    }

    /**
     * 悬浮窗防抢焦点红线：默认强制锁死 `FLAG_NOT_FOCUSABLE`，仅提词输入框打开时临时解锁，收起立即恢复。
     */
    private fun setCardFocusable(focusable: Boolean) {
        val root = expandedRoot ?: return
        expandedLp.flags = if (focusable) {
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        } else {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        }
        updateViewLayoutSafe(root, expandedLp)
    }

    private fun updateSubPanelVisibility() {
        if (!::ttInlinePanel.isInitialized) return
        ttInlinePanel.visibility = if (isTtPanelOpen) View.VISIBLE else View.GONE
        langPickerPanel.visibility = if (isLangPanelOpen) View.VISIBLE else View.GONE
        promptInlinePanel.visibility = if (isPromptPanelOpen) View.VISIBLE else View.GONE
    }

    private fun isEnglishUi(s: AppSettings = latestSettings): Boolean =
        s.uiLanguage.equals("en", ignoreCase = true)

    private fun applyOverlayLanguage(s: AppSettings) {
        val isEn = isEnglishUi(s)
        ttFontRowLabel.text = if (isEn) "Size" else "字号"
        ttFontSmallBtn.text = if (isEn) "S" else "小"
        ttFontMedBtn.text = if (isEn) "M" else "中"
        ttFontLargeBtn.text = if (isEn) "L" else "大"
        ttModeRowLabel.text = if (isEn) "View" else "显示"
        ttModeBiBtn.text = if (isEn) "Bilingual" else "双语对照"
        ttModeTargetBtn.text = if (isEn) "Target Only" else "仅译文"
        ttAlphaLabel.text = if (isEn) "Opacity ${s.overlayAlphaPercent}%" else "背景透明度 ${s.overlayAlphaPercent}%"
        ttHandleLabel.text = if (isEn) "Edge Wake Handle (Click-through)" else "穿透态侧边唤醒把手"
        ttSrcRowLabel.text = if (isEn) "Audio" else "音源"
        ttSrcMicBtn.text = if (isEn) "Mic" else "麦克风"
        ttSrcPlaybackBtn.text = if (isEn) "System Audio" else "系统内录"
        ttSrcCallBtn.text = if (isEn) "Speaker" else "免提通话"
        ttReturnBtn.text = if (isEn) "Open Main App · Seamless Handoff ›" else "打开主界面 · 无缝接管当前会话 ›"
        ttWidthRowLabel?.text = if (isEn) "Width" else "幅面"
        ttWidthStdBtn?.text = if (isEn) "Standard 520dp" else "标准 520dp"
        ttWidthCinemaBtn?.text = if (isEn) "Cinema 760dp" else "影院 760dp"
        ttResetPosBtn?.text = if (isEn) "Bottom Center" else "底部居中"

        langSrcRowLabel.text = if (isEn) "From" else "听写"
        langSrcBtns[SpokenLanguage.DA]?.text = if (isEn) "Danish" else "丹麦"
        langSrcBtns[SpokenLanguage.ZH_EN_AUTO]?.text = if (isEn) "ZH/EN" else "中英"
        langSrcBtns[SpokenLanguage.ZH]?.text = if (isEn) "Chinese" else "中文"
        langSrcBtns[SpokenLanguage.EN]?.text = if (isEn) "English" else "英语"
        langTgtRowLabel.text = if (isEn) "To" else "译为"
        langTgtBtns[SpokenLanguage.ZH]?.text = if (isEn) "Chinese" else "中文"
        langTgtBtns[SpokenLanguage.EN]?.text = if (isEn) "English" else "英语"
        langTgtBtns[SpokenLanguage.DA]?.text = if (isEn) "Danish" else "丹麦"
        langSwapBtn.text = if (isEn) "⇄ Swap" else "⇄ 互换"

        promptEditText.hint = if (isEn) "Enter Chinese to translate..." else "输入中文生成提词..."
        promptSendBtn.text = if (isEn) "Go" else "翻译"
        val curTgt = coordinator?.uiState?.value?.promptSpeak?.targetLang ?: SpokenLanguage.DA
        promptTargetBtn.text = when {
            isEn && curTgt == SpokenLanguage.EN -> "→ EN"
            isEn -> "→ DA"
            curTgt == SpokenLanguage.EN -> "→英语"
            else -> "→丹麦语"
        }

        collapseTopBtn.contentDescription = if (isEn) "Collapse overlay" else "收起为四行穿透条"
        ttTopBtn.contentDescription = if (isEn) "Overlay settings" else "字幕设置"
        copyBottomBtn.contentDescription = if (isEn) "Copy snippet" else "复制当前双语片段"
        starBtn.contentDescription = if (isEn) "Star session" else "星标重点"
        promptBottomBtn.contentDescription = if (isEn) "Quick prompt" else "输入提词"
        stopBottomBtn.contentDescription = if (isEn) "Stop session" else "停止听译并归档"
    }

    private fun applyOverlayStyle(s: AppSettings) {
        if (expandedRoot == null) return
        val isGold = s.uiTheme.equals("OBSIDIAN_GOLD", ignoreCase = true)
        val alphaInt = ((s.overlayAlphaPercent.coerceIn(65, 92) / 100f) * 255f).toInt().coerceIn(150, 236)
        val cardColor = if (isGold) Color.argb(alphaInt, 22, 19, 15) else Color.argb(alphaInt, 19, 22, 25)
        val themeAccent = if (isGold) 0xFFC9A96E.toInt() else 0xFFB2C0CC.toInt()
        expandedCardBg.setColor(cardColor)
        if (::ttReturnBtn.isInitialized) ttReturnBtn.setTextColor(themeAccent)
        if (::ttSeekFillDrawable.isInitialized) ttSeekFillDrawable.setColor(themeAccent)
        if (::promptOutputTv.isInitialized) promptOutputTv.setTextColor(themeAccent)

        val fontF = s.overlayFontSizeSp.toFloat()
        sourceStreamTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, fontF)
        targetStreamTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, fontF)
        minimalPillView.setStyle(s.overlayFontSizeSp, s.overlayAlphaPercent, s.uiTheme)

        styleChip(ttFontSmallBtn, s.overlayFontSizeSp <= 14)
        styleChip(ttFontMedBtn, s.overlayFontSizeSp in 15..17)
        styleChip(ttFontLargeBtn, s.overlayFontSizeSp >= 18)

        val targetOnly = s.overlayDisplayMode.equals("TARGET_ONLY", ignoreCase = true)
        styleChip(ttModeBiBtn, !targetOnly)
        styleChip(ttModeTargetBtn, targetOnly)
        sourceStreamTv.visibility = if (targetOnly) View.GONE else View.VISIBLE

        ttWidthRowContainer?.visibility = if (isTabletDevice()) View.VISIBLE else View.GONE
        val isCinema = s.overlayWidthPreset.equals(OverlayGeometryCalculator.PRESET_CINEMA, ignoreCase = true)
        ttWidthStdBtn?.let { styleChip(it, !isCinema) }
        ttWidthCinemaBtn?.let { styleChip(it, isCinema) }
        syncOverlayGeometry(resetToBottomCenter = false)

        applyOverlayLanguage(s)
        if (ttAlphaSeek.progress != (s.overlayAlphaPercent - 65).coerceIn(0, 27)) {
            ttAlphaSeek.progress = (s.overlayAlphaPercent - 65).coerceIn(0, 27)
        }
        if (ttSideHandleSwitch.isChecked != s.overlaySideHandleEnabled) {
            ttSideHandleSwitch.isChecked = s.overlaySideHandleEnabled
        }
        updateEdgeHandleVisibility()
    }

    private fun renderOverlayState(st: OverlaySubtitleState) {
        if (expandedRoot == null) return
        val prevTarget = lastLiveTargetForLcp
        val curLiveTgt = st.liveTargetText.trim()
        val isEn = isEnglishUi()

        langCapsuleBtn.text = formatFullPairTitle(st.sourceLang, st.targetLang, isEn)
        starBtn.setHighlighted(st.isStarred)

        styleChip(ttSrcMicBtn, st.activeAudioSource == AudioSources.MIC)
        styleChip(ttSrcPlaybackBtn, st.activeAudioSource == AudioSources.PLAYBACK)
        styleChip(ttSrcCallBtn, st.activeAudioSource == AudioSources.CALL_SPEAKER)

        // 提词实时流输出同步
        val promptOut = coordinator?.uiState?.value?.promptSpeak?.danishOutput.orEmpty()
        if (isPromptPanelOpen && promptOut.isNotBlank()) {
            promptOutputTv.visibility = View.VISIBLE
            promptOutputTv.text = promptOut
        } else if (!isPromptPanelOpen) {
            promptOutputTv.visibility = View.GONE
        }

        if (isExpanded) {
            val (srcSeg, tgtSeg) = OverlayStreamFormatter.buildExpandedContent(st, prevTarget, isEnglish = isEn)
            val displaySrc = if (srcSeg.fullText.isBlank() && st.isSessionRunning) {
                val listeningText = if (isEn) {
                    "Listening (${langNameNative(st.sourceLang, true)})..."
                } else {
                    "正在聆听${st.sourceLang.displayName}..."
                }
                StreamingTextSegments("", listeningText)
            } else {
                srcSeg
            }
            sourceStreamTv.text = buildSpannable(displaySrc)
            targetStreamTv.text = buildSpannable(tgtSeg)
            targetStreamTv.visibility = if (tgtSeg.fullText.isBlank()) View.GONE else View.VISIBLE

            val note = flashStatusText ?: buildString {
                val srcLabel = if (isEn) {
                    when (st.activeAudioSource) {
                        AudioSources.PLAYBACK -> "System Audio"
                        AudioSources.CALL_SPEAKER -> "Speakerphone"
                        else -> "Mic"
                    }
                } else {
                    st.activeSourceLabel
                }
                append(srcLabel)
                val sameLangNote = st.recentLines.lastOrNull()?.isSameLang == true && st.liveTargetText.isBlank()
                if (sameLangNote) {
                    append(if (isEn) " · Same Lang" else " · 同语免译")
                }
                if (st.isThermalMtPaused) {
                    append(if (isEn) " · Thermal pause" else " · 高温保护")
                } else if (!isEn && st.engineStatusNote.isNotBlank()) {
                    append(" · ").append(st.engineStatusNote)
                }
            }
            microStatusTv.text = note
            streamScroll.post { streamScroll.fullScroll(View.FOCUS_DOWN) }
        } else {
            val minimal = OverlayStreamFormatter.buildMinimalContent(
                state = st,
                displayMode = latestSettings.overlayDisplayMode,
                previousLiveTarget = prevTarget,
                isEnglish = isEn
            )
            minimalPillView.updateContent(minimal)
        }
        lastLiveTargetForLcp = curLiveTgt
    }

    private fun langNameNative(lang: SpokenLanguage, isEn: Boolean): String = if (isEn) {
        when (lang) {
            SpokenLanguage.DA -> "Danish"
            SpokenLanguage.ZH -> "Chinese"
            SpokenLanguage.EN -> "English"
            SpokenLanguage.ZH_EN_AUTO -> "ZH/EN"
        }
    } else {
        lang.displayName
    }

    private fun formatFullPairTitle(src: SpokenLanguage, dst: SpokenLanguage, isEn: Boolean): String {
        val s = if (isEn) {
            when (src) {
                SpokenLanguage.DA -> "Danish"
                SpokenLanguage.ZH -> "Chinese"
                SpokenLanguage.EN -> "English"
                SpokenLanguage.ZH_EN_AUTO -> "ZH/EN"
            }
        } else {
            when (src) {
                SpokenLanguage.DA -> "丹麦语"
                SpokenLanguage.ZH -> "中文"
                SpokenLanguage.EN -> "英语"
                SpokenLanguage.ZH_EN_AUTO -> "中英"
            }
        }
        val d = if (isEn) {
            when (dst) {
                SpokenLanguage.DA -> "Danish"
                SpokenLanguage.EN -> "English"
                else -> "Chinese"
            }
        } else {
            when (dst) {
                SpokenLanguage.DA -> "丹麦语"
                SpokenLanguage.EN -> "英语"
                else -> "简体中文"
            }
        }
        return "$s → $d"
    }

    private fun buildSpannable(seg: StreamingTextSegments): CharSequence {
        if (seg.fixedPrefix.isEmpty() && seg.provisionalTail.isEmpty()) return ""
        val sb = SpannableStringBuilder()
        if (seg.fixedPrefix.isNotEmpty()) {
            val i0 = sb.length
            sb.append(seg.fixedPrefix)
            sb.setSpan(ForegroundColorSpan(Color.WHITE), i0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (seg.provisionalTail.isNotEmpty()) {
            val i1 = sb.length
            sb.append(seg.provisionalTail)
            sb.setSpan(ForegroundColorSpan(0x80FFFFFF.toInt()), i1, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return sb
    }

    private fun copyCurrentSnippet() {
        val isEn = isEnglishUi()
        val text = latestState.copySnippetText.trim()
        if (text.isEmpty()) {
            flashMicroStatus(if (isEn) "Nothing to copy yet" else "暂无可复制文本")
            return
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(if (isEn) "DKApp Subtitles" else "DKApp 字幕片段", text))
        flashMicroStatus(if (isEn) "Snippet copied" else "已复制当前片段到剪贴板")
    }

    private fun flashMicroStatus(msg: String) {
        flashStatusText = msg
        renderOverlayState(latestState)
        copyFlashJob?.cancel()
        copyFlashJob = scope.launch {
            delay(1_800L)
            flashStatusText = null
            renderOverlayState(latestState)
        }
    }

    private fun openMainActivitySeamless() {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        } ?: return
        startActivity(launchIntent)
        cleanupAndStopSelf()
    }

    private fun cleanupAndStopSelf() {
        if (isStoppingService) return
        isStoppingService = true
        removeAllWindows()
        stopSelf()
    }

    private fun removeAllWindows() {
        expandedRoot?.let { runCatching { windowManager.removeViewImmediate(it) } }
        minimalRoot?.let { runCatching { windowManager.removeViewImmediate(it) } }
        edgeHandleView?.let { runCatching { windowManager.removeViewImmediate(it) } }
        expandedRoot = null
        minimalRoot = null
        edgeHandleView = null
    }

    override fun onDestroy() {
        collectJob?.cancel()
        settingsJob?.cancel()
        handleFadeJob?.cancel()
        copyFlashJob?.cancel()
        scope.cancel()
        removeAllWindows()
        super.onDestroy()
    }

    private fun updateViewLayoutSafe(view: View?, lp: WindowManager.LayoutParams) {
        if (view != null && view.isAttachedToWindow) {
            runCatching { windowManager.updateViewLayout(view, lp) }
        }
    }

    private fun addChipRow(
        parent: LinearLayout,
        title: String,
        topMarginDp: Int = 0,
        titleOut: ((TextView) -> Unit)? = null
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                if (topMarginDp > 0) topMargin = dp(topMarginDp)
            }
        }
        val titleTv = TextView(this).apply {
            text = title
            setTextColor(0xAAFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(dp(44), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        titleOut?.invoke(titleTv)
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            background = pillDrawable(0x0DFFFFFF, radiusDp = 12)
            setPadding(dp(3), dp(3), dp(3), dp(3))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        scroll.addView(inner)
        row.addView(titleTv)
        row.addView(scroll)
        parent.addView(row)
        return inner
    }

    private fun chipTextButton(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setPadding(dp(10), dp(5), dp(10), dp(5))
        background = pillDrawable(0x28FFFFFF, radiusDp = 12)
        setOnClickListener { onClick() }
    }

    private fun styleChip(tv: TextView, selected: Boolean) {
        tv.background = pillDrawable(
            color = if (selected) 0x26FFFFFF else Color.TRANSPARENT,
            radiusDp = 9
        )
        tv.setTextColor(if (selected) Color.WHITE else 0x99FFFFFF.toInt())
        tv.typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }

    private fun pillDrawable(color: Int, radiusDp: Int) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radiusDp).toFloat()
        setColor(color)
    }

    private fun spaceH(widthDp: Int) = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(dp(widthDp), 1)
    }

    private fun getStatusBarHeight(): Int {
        val resId = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (resId > 0) resources.getDimensionPixelSize(resId) else dp(32)
    }

    @SuppressLint("ClickableViewAccessibility")
    private inline fun attach2dDrag(
        target: View,
        crossinline onDragDelta: (Int, Int) -> Unit,
        crossinline onRelease: () -> Unit
    ) {
        var lastRawX = 0f
        var lastRawY = 0f
        target.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastRawX = ev.rawX
                    lastRawY = ev.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - lastRawX).toInt()
                    val dy = (ev.rawY - lastRawY).toInt()
                    if (dx != 0 || dy != 0) {
                        lastRawX = ev.rawX
                        lastRawY = ev.rawY
                        onDragDelta(dx, dy)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    onRelease()
                    true
                }
                else -> false
            }
        }
    }

    private enum class GlyphKind { COLLAPSE, TT, COPY, STAR, PROMPT, STOP }

    private inner class GlyphCircleButton(
        context: Context,
        private val kind: GlyphKind,
        sizeDp: Int
    ) : View(context) {
        private var highlighted = false
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 1.9f * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
            textSize = sp(14f)
        }
        private val tmpRect = RectF()
        private val tmpPath = Path()

        init {
            val sizePx = dp(sizeDp)
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (kind == GlyphKind.STOP) Color.WHITE else 0x2EFFFFFF)
            }
            isClickable = true
            isFocusable = false
        }

        fun setHighlighted(active: Boolean) {
            if (highlighted == active) return
            highlighted = active
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            when (kind) {
                GlyphKind.COLLAPSE -> {
                    val o = width * 0.16f
                    val a = width * 0.28f
                    // 左下斜指向内 & 右上斜指向内
                    canvas.drawLine(cx - a, cy - a, cx - o * 0.35f, cy - o * 0.35f, strokePaint)
                    canvas.drawLine(cx - o * 0.35f, cy - o * 0.35f, cx - o * 0.35f, cy - o * 1.15f, strokePaint)
                    canvas.drawLine(cx - o * 0.35f, cy - o * 0.35f, cx - o * 1.15f, cy - o * 0.35f, strokePaint)

                    canvas.drawLine(cx + a, cy + a, cx + o * 0.35f, cy + o * 0.35f, strokePaint)
                    canvas.drawLine(cx + o * 0.35f, cy + o * 0.35f, cx + o * 0.35f, cy + o * 1.15f, strokePaint)
                    canvas.drawLine(cx + o * 0.35f, cy + o * 0.35f, cx + o * 1.15f, cy + o * 0.35f, strokePaint)
                }
                GlyphKind.TT -> {
                    val baseY = cy - (textPaint.descent() + textPaint.ascent()) / 2f
                    canvas.drawText("Tᴛ", cx, baseY, textPaint)
                }
                GlyphKind.COPY -> {
                    val s = width * 0.20f
                    tmpRect.set(cx - s * 0.9f, cy - s * 1.1f, cx + s * 0.5f, cy + s * 0.6f)
                    canvas.drawRoundRect(tmpRect, 2.5f * density, 2.5f * density, strokePaint)
                    tmpRect.set(cx - s * 0.2f, cy - s * 0.4f, cx + s * 1.1f, cy + s * 1.1f)
                    fillPaint.color = 0xCC181A1E.toInt()
                    canvas.drawRoundRect(tmpRect, 2.5f * density, 2.5f * density, fillPaint)
                    canvas.drawRoundRect(tmpRect, 2.5f * density, 2.5f * density, strokePaint)
                }
                GlyphKind.STAR -> {
                    tmpPath.reset()
                    val outerR = width * 0.25f
                    val innerR = outerR * 0.44f
                    for (i in 0 until 10) {
                        val r = if (i % 2 == 0) outerR else innerR
                        val ang = Math.toRadians((-90 + i * 36).toDouble())
                        val px = cx + (r * cos(ang)).toFloat()
                        val py = cy + (r * sin(ang)).toFloat()
                        if (i == 0) tmpPath.moveTo(px, py) else tmpPath.lineTo(px, py)
                    }
                    tmpPath.close()
                    if (highlighted) {
                        fillPaint.color = 0xFFFBBF24.toInt()
                        canvas.drawPath(tmpPath, fillPaint)
                    } else {
                        canvas.drawPath(tmpPath, strokePaint)
                    }
                }
                GlyphKind.PROMPT -> {
                    val baseY = cy - (textPaint.descent() + textPaint.ascent()) / 2f
                    canvas.drawText("译", cx, baseY, textPaint)
                }
                GlyphKind.STOP -> {
                    val half = width * 0.165f
                    tmpRect.set(cx - half, cy - half, cx + half, cy + half)
                    fillPaint.color = 0xFF111316.toInt()
                    canvas.drawRoundRect(tmpRect, dp(3).toFloat(), dp(3).toFloat(), fillPaint)
                }
            }
        }
    }

    /**
     * 穿透态侧边极细把手：在 `onLayout` 声明 `systemGestureExclusionRects`，防止与 ColorOS/Android 侧滑返回冲突。
     */
    private inner class EdgeHandleView(context: Context) : View(context) {
        private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xE6F8FAFC.toInt()
            style = Paint.Style.FILL
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x77111316
            style = Paint.Style.STROKE
            strokeWidth = 1f * density
        }
        private val rect = RectF()
        private val exclusionRects = mutableListOf(Rect())

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            super.onLayout(changed, left, top, right, bottom)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && width > 0 && height > 0) {
                exclusionRects[0].set(0, 0, width, height)
                systemGestureExclusionRects = exclusionRects
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val barW = dp(6).toFloat()
            val padV = dp(8).toFloat()
            val isLeft = latestSettings.overlayHandleSide.equals("LEFT", ignoreCase = true)
            val barLeft = if (isLeft) dp(3).toFloat() else (width - dp(3) - barW)
            rect.set(barLeft, padV, barLeft + barW, height - padV)
            val r = dp(3).toFloat()
            canvas.drawRoundRect(rect, r, r, barPaint)
            canvas.drawRoundRect(rect, r, r, borderPaint)
        }
    }

    companion object {
        const val ACTION_START_EXPANDED = "com.dkapp.overlay.ACTION_START_EXPANDED"
        const val ACTION_EXPAND = "com.dkapp.overlay.ACTION_EXPAND"
        const val ACTION_COLLAPSE = "com.dkapp.overlay.ACTION_COLLAPSE"
        const val ACTION_TOGGLE_EXPAND = "com.dkapp.overlay.ACTION_TOGGLE_EXPAND"
        const val ACTION_STOP_OVERLAY = "com.dkapp.overlay.ACTION_STOP_OVERLAY"

        fun startExpanded(context: Context) {
            context.startService(
                Intent(context, OverlaySubtitleService::class.java).setAction(ACTION_START_EXPANDED)
            )
        }

        fun expand(context: Context) {
            context.startService(
                Intent(context, OverlaySubtitleService::class.java).setAction(ACTION_EXPAND)
            )
        }

        fun stop(context: Context) {
            context.stopService(
                Intent(context, OverlaySubtitleService::class.java)
            )
        }
    }
}
