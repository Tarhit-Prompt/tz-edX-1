package com.tzerone.tzphotoedit

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.tzerone.tzphotoedit.engine.TzPhotoEditRenderer
import com.tzerone.tzphotoedit.model.AppSettingsData
import com.tzerone.tzphotoedit.model.AppSettingsStore
import com.tzerone.tzphotoedit.model.BezierLayer
import com.tzerone.tzphotoedit.model.ImageLayer
import com.tzerone.tzphotoedit.model.MediaImportHelper
import com.tzerone.tzphotoedit.model.StudioTab
import com.tzerone.tzphotoedit.model.TextLayer
import com.tzerone.tzphotoedit.model.ToolArea
import com.tzerone.tzphotoedit.model.ToolsModifierStore
import com.tzerone.tzphotoedit.ui.AdvanceDialogs
import com.tzerone.tzphotoedit.ui.showGridSnapSettingsDialogImpl
import com.tzerone.tzphotoedit.ui.Dialogs
import com.tzerone.tzphotoedit.ui.StickerDialog
import com.tzerone.tzphotoedit.ui.ThemeManager
import kotlin.math.min
import kotlin.math.roundToInt

internal fun MainActivity.setupTabsImpl() {
    binding.tabThemes.setOnClickListener { switchTab(StudioTab.THEMES) }
    binding.tabText.setOnClickListener { switchTab(StudioTab.TEXT) }
    binding.tabImage.setOnClickListener { switchTab(StudioTab.IMAGE) }
    binding.tabShapes.setOnClickListener { switchTab(StudioTab.SHAPES) }
    binding.tabBg.setOnClickListener { switchTab(StudioTab.BG) }
    binding.tabEffects.setOnClickListener { switchTab(StudioTab.EFFECTS) }

    binding.tabsBarScroll.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
        val newWidth = right - left
        if (newWidth > 0 && newWidth != lastFooterTabWidth) {
            lastFooterTabWidth = newWidth
            binding.tabsBarScroll.post {
                if (!isDestroyed && !isFinishing) rebuildFooterTabs()
            }
        }
    }
    rebuildFooterTabs()
}

internal fun MainActivity.footerTabForToolIdImpl(toolId: String): Pair<StudioTab, View>? = when (toolId) {
    "footer_themes" -> StudioTab.THEMES to binding.tabThemes
    "footer_text" -> StudioTab.TEXT to binding.tabText
    "footer_image" -> StudioTab.IMAGE to binding.tabImage
    "footer_shapes" -> StudioTab.SHAPES to binding.tabShapes
    "footer_bg" -> StudioTab.BG to binding.tabBg
    "footer_effects" -> StudioTab.EFFECTS to binding.tabEffects
    else -> null
}

internal fun MainActivity.rebuildFooterTabsImpl(settings: AppSettingsData = AppSettingsStore.get(this)) {
    if (!isBindingInitialized) return
    val entries = ToolsModifierStore.getTools(this, ToolArea.FOOTER)
    val orderedTabs = ArrayList<Triple<StudioTab, View, Boolean>>(entries.size)
    val seenIds = HashSet<String>(entries.size)
    for (entry in entries) {
        val pair = footerTabForToolId(entry.id) ?: continue
        seenIds.add(entry.id)
        val visible = isTabVisibleInFooter(pair.first, settings)
        orderedTabs.add(Triple(pair.first, pair.second, visible))
    }
    for (fallbackId in listOf(
        "footer_themes",
        "footer_text",
        "footer_image",
        "footer_shapes",
        "footer_bg",
        "footer_effects"
    )) {
        if (fallbackId !in seenIds) {
            footerTabForToolId(fallbackId)?.let { pair ->
                orderedTabs.add(Triple(pair.first, pair.second, isTabVisibleInFooter(pair.first, settings)))
            }
        }
    }

    val visibleCount = orderedTabs.count { it.third }.coerceAtLeast(1)
    val slotsInViewport = visibleCount.coerceAtMost(5)
    val availW = binding.tabsBarScroll.width.takeIf { it > 0 }
        ?: resources.displayMetrics.widthPixels
    val baseTabW = (availW / slotsInViewport).coerceAtLeast(dp(56))
    val remPx = availW % slotsInViewport

    binding.tabsBar.removeAllViews()
    var visibleIdx = 0
    for ((_, view, isVisible) in orderedTabs) {
        val w = if (isVisible) {
            val extra = if (visibleIdx < remPx) 1 else 0
            visibleIdx++
            baseTabW + extra
        } else {
            baseTabW
        }
        val lp = LinearLayout.LayoutParams(w, LinearLayout.LayoutParams.MATCH_PARENT)
        view.visibility = if (isVisible) View.VISIBLE else View.GONE
        binding.tabsBar.addView(view, lp)
    }
    syncTabHighlight()
}

internal fun MainActivity.isTabVisibleInFooterImpl(tab: StudioTab, settings: AppSettingsData): Boolean {
    val footerVisibility = ToolsModifierStore.getTools(this, ToolArea.FOOTER).associate { it.id to it.visible }
    return when (tab) {
        StudioTab.THEMES -> footerVisibility["footer_themes"] ?: settings.footerShowTemplates
        StudioTab.TEXT -> footerVisibility["footer_text"] ?: settings.footerShowText
        StudioTab.IMAGE -> footerVisibility["footer_image"] ?: settings.footerShowImage
        StudioTab.SHAPES -> footerVisibility["footer_shapes"] ?: settings.footerShowShapes
        StudioTab.BG -> footerVisibility["footer_bg"] ?: settings.footerShowBg
        StudioTab.EFFECTS -> settings.effectsEnabled && (footerVisibility["footer_effects"] ?: settings.footerShowEffectsTab)
    }
}

internal fun MainActivity.fallbackVisibleFooterTabImpl(settings: AppSettingsData, preferred: StudioTab? = null): StudioTab {
    if (preferred != null && preferred != StudioTab.EFFECTS && isTabVisibleInFooter(preferred, settings)) {
        return preferred
    }
    for (entry in ToolsModifierStore.getTools(this, ToolArea.FOOTER)) {
        val tab = footerTabForToolId(entry.id)?.first ?: continue
        if (isTabVisibleInFooter(tab, settings)) return tab
    }
    val order = listOf(StudioTab.TEXT, StudioTab.THEMES, StudioTab.IMAGE, StudioTab.SHAPES, StudioTab.BG)
    return order.firstOrNull { isTabVisibleInFooter(it, settings) } ?: StudioTab.TEXT
}

internal fun MainActivity.switchTabImpl(tab: StudioTab) {
    val settings = AppSettingsStore.get(this)
    val resolvedTab = if (tab == StudioTab.EFFECTS && !settings.effectsEnabled) {
        Toast.makeText(this, "Effects drawer is disabled in Settings", Toast.LENGTH_SHORT).show()
        return
    } else tab
    val isSameTab = (resolvedTab == activeTab)
    if (resolvedTab != StudioTab.EFFECTS) {
        lastNonEffectsTab = resolvedTab
    }
    if (isSameTab && !optionExpandController.isOpen()) {
        hideStylesPopup()
        if (isBottomStripInitialized) {
            bottomStripController.scrollToStart()
        }
        return
    }
    activeTab = resolvedTab
    hideStylesPopup()
    optionExpandController.discardOrFinishForExternalAction(commitLiveEdits = true)
    syncTabHighlight()
    renderBottomOptionsStrip()
    if (isSameTab && isBottomStripInitialized) {
        bottomStripController.scrollToStart()
    }
}

internal fun MainActivity.syncTabHighlightImpl() {
    val dark = ThemeManager.isDark(this)
    val activeColor = ThemeManager.tabActiveColor(dark)
    val inactiveColor = ThemeManager.tabInactiveColor(dark)
    val items = listOf(
        Triple(StudioTab.THEMES, binding.ivTabThemes, binding.tvTabThemes),
        Triple(StudioTab.TEXT, binding.ivTabText, binding.tvTabText),
        Triple(StudioTab.IMAGE, binding.ivTabImage, binding.tvTabImage),
        Triple(StudioTab.SHAPES, binding.ivTabShapes, binding.tvTabShapes),
        Triple(StudioTab.BG, binding.ivTabBg, binding.tvTabBg),
        Triple(StudioTab.EFFECTS, binding.ivTabEffects, binding.tvTabEffects)
    )
    for ((tab, iv, tv) in items) {
        val selected = tab == activeTab
        val tint = if (selected) activeColor else inactiveColor
        iv.alpha = 1f
        tv.alpha = 1f
        iv.setColorFilter(tint)
        tv.setTextColor(tint)
        tv.typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }
}

internal fun MainActivity.getBorderlessBgResImpl(): Int {
    cachedBorderlessBgRes?.let { return it }
    val outVal = TypedValue()
    theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, outVal, true)
    return outVal.resourceId.also { cachedBorderlessBgRes = it }
}

internal fun MainActivity.renderBottomOptionsStripImpl() {
    if (isBottomStripInitialized) {
        bottomStripController.render()
    }
}

internal fun MainActivity.openStickersDialogImpl() {
    StickerDialog.show(
        context = this,
        onRequestAddStickers = { onAdded ->
            pendingStickerRefresh = onAdded
            pickCustomStickersLauncher.launch(Unit)
        },
        onStickerSelected = { file, label ->
            val path = file.absolutePath
            val dims = MediaImportHelper.readBitmapDimensions(path)
            val ab = project.activeArtboard()
            val maxSide = (min(ab.width, ab.height) * 0.42f).coerceIn(180f, 440f)
            val scale = min(
                maxSide / dims.first.coerceAtLeast(1),
                maxSide / dims.second.coerceAtLeast(1)
            ).coerceAtMost(1f)
            val w = (dims.first * scale).coerceAtLeast(72f)
            val h = (dims.second * scale).coerceAtLeast(72f)
            activeTab = StudioTab.IMAGE
            lastNonEffectsTab = StudioTab.IMAGE
            addLayer(
                ImageLayer(
                    id = "sticker_${System.currentTimeMillis()}_${MediaImportHelper.nextSequenceId()}",
                    name = label.ifBlank { "Sticker" },
                    x = ab.x + ab.width / 2f,
                    y = ab.y + ab.height / 2f,
                    width = w,
                    height = h,
                    uriString = path
                )
            )
        }
    )
}

internal fun MainActivity.startNewBezierImpl() {
    optionExpandController.discardOrFinishForExternalAction(commitLiveEdits = true)
    val prevProject = project
    val prevSelectedId = selectedLayerId
    val ab = project.activeArtboard()
    val bz = BezierLayer(
        id = "bezier_${System.currentTimeMillis()}_${MediaImportHelper.nextSequenceId()}",
        name = "Bezier Curve",
        x = ab.x + ab.width / 2f,
        y = ab.y + ab.height / 2f,
        width = ab.width * 0.7f,
        height = ab.height * 0.7f
    )
    selectedLayerIds = emptySet()
    selectedLayerId = bz.id
    if (isLayersDrawerInitialized) {
        layersDrawerController.setExternalSelection(emptySet(), refreshList = false)
    }
    applyProjectLive(project.copy(layers = project.layers + bz))
    syncUi()
    optionExpandController.openTool(
        toolId = "bezier_edit",
        title = "Bezier (Tap to add points)",
        snapshotOverride = prevProject,
        selectedIdOverride = prevSelectedId
    )
}

internal fun MainActivity.openTextEditorForImpl(layer: TextLayer) {
    dismissLayerQuickContextPopup()
    Dialogs.showTextEditorDialog(this, layer.text) { newText ->
        mutateProject(pushToHistory = true) { p ->
            p.copy(layers = p.layers.map { l ->
                if (l is TextLayer && l.id == layer.id) {
                    val updated = l.copy(text = newText, name = newText.take(18))
                    TzPhotoEditRenderer.remeasureTextLayer(updated, l, this)
                } else l
            })
        }
    }
}

internal fun MainActivity.openAdvanceImageSizeImpl() {
    optionExpandController.discardOrFinishForExternalAction(commitLiveEdits = true)
    AdvanceDialogs.showAdvanceImageSizeDialog(this, project) { updated ->
        mutateProject(pushToHistory = true) {
            if (updated.artboards.isNotEmpty()) {
                updated.resizingArtboard(updated.activeArtboard().id, updated.width, updated.height)
            } else {
                updated
            }
        }
        binding.canvasStage.fitToScreen()
    }
}

internal fun MainActivity.openGridSnapSettingsImpl() {
    optionExpandController.discardOrFinishForExternalAction(commitLiveEdits = true)
    val curSettings = AppSettingsStore.get(this)
    AdvanceDialogs.showGridSnapSettingsDialogImpl(
        context = this,
        initialGrid = project.grid,
        project = project,
        selectedGuideIsHorizontal = binding.canvasStage.selectedGuideIsHorizontal,
        selectedGuideIndex = binding.canvasStage.selectedGuideIndex,
        initialAdvancedGrid = curSettings.advancedGridTool,
        onAdvancedGridChange = { en ->
            binding.canvasStage.advancedGridTool = en
            syncGridOverlayState()
        },
        onLiveChange = { g ->
            binding.canvasStage.grid = g
            project = project.copy(grid = g)
            syncFloatingGridBar()
        },
        onConfirm = { g ->
            AppSettingsStore.update(this) {
                it.copy(
                    snapEnabled = g.snap,
                    artboardSnapEnabled = g.artboardSnap,
                    advancedGridTool = binding.canvasStage.advancedGridTool
                )
            }
            mutateProject(pushToHistory = true) { p -> p.copy(grid = g) }
            syncFloatingGridBar()
        }
    )
}

internal fun MainActivity.setupFloatingGridBarImpl() {
    binding.btnGridMagnet.setOnClickListener {
        val nextSnap = !project.grid.snap
        val next = project.grid.copy(snap = nextSnap)
        AppSettingsStore.update(this) { it.copy(snapEnabled = nextSnap) }
        project = project.copy(grid = next)
        binding.canvasStage.project = project
        binding.canvasStage.grid = next
        syncFloatingGridBar()
        saveAutoSave()
    }
    binding.btnGridEditToggle.setOnClickListener {
        binding.canvasStage.gridEditMode = !binding.canvasStage.gridEditMode
        syncFloatingGridBar()
    }
    binding.btnGridAddH.setOnClickListener {
        binding.canvasStage.addGuide(horizontal = true)
        syncFloatingGridBar()
    }
    binding.btnGridSubH.setOnClickListener {
        binding.canvasStage.removeGuide(horizontal = true)
        syncFloatingGridBar()
    }
    binding.btnGridClearH.setOnClickListener {
        binding.canvasStage.clearAxisGuides(horizontal = true)
        syncFloatingGridBar()
    }
    binding.btnGridAddV.setOnClickListener {
        binding.canvasStage.addGuide(horizontal = false)
        syncFloatingGridBar()
    }
    binding.btnGridSubV.setOnClickListener {
        binding.canvasStage.removeGuide(horizontal = false)
        syncFloatingGridBar()
    }
    binding.btnGridClearV.setOnClickListener {
        binding.canvasStage.clearAxisGuides(horizontal = false)
        syncFloatingGridBar()
    }
    binding.btnGridPos.setOnClickListener {
        showGuidePositionDialog()
    }
    binding.btnGridDelGuide.setOnClickListener {
        val res = binding.canvasStage.deleteSelectedGuide()
        if (res == null) {
            Toast.makeText(this, "Tap a guide line to select it first", Toast.LENGTH_SHORT).show()
        }
    }
    binding.btnGridCount.setOnClickListener {
        showGridSlidersBottomPopup()
    }
    binding.btnGridSettings.setOnClickListener {
        showGridSlidersBottomPopup()
    }
    syncFloatingGridBar()
}

internal fun MainActivity.syncFloatingGridBarImpl() {
    val dark = ThemeManager.isDark(this)
    val gridOn = project.grid.enabled
    binding.btnGrid.alpha = 1f
    val blue = ThemeManager.accentBlue(dark)
    val blueFill = Color.argb(if (dark) 62 else 34, Color.red(blue), Color.green(blue), Color.blue(blue))
    fun makeGridBlueActiveDrawable() = GradientDrawable().apply {
        setColor(blueFill)
        cornerRadius = dp(8).toFloat()
        setStroke(dp(1), blue)
    }

    if (gridOn) {
        binding.btnGrid.background = makeGridBlueActiveDrawable()
        binding.btnGrid.setColorFilter(blue)
    } else {
        val borderlessRes = getBorderlessBgRes()
        if (borderlessRes != 0) {
            binding.btnGrid.setBackgroundResource(borderlessRes)
        } else {
            binding.btnGrid.background = null
        }
        binding.btnGrid.setColorFilter(ThemeManager.textPrimary(dark))
    }
    val showBar = gridOn && !isFullscreen && (!optionExpandController.isOpen() || optionExpandController.activeToolId == "pick_shape")
    binding.floatingGridBar.visibility = if (showBar) View.VISIBLE else View.GONE
    if (!showBar) return

    val divColor = ThemeManager.dividerColor(dark)
    binding.floatingGridBarCard.background = hudCardBackground(dark)
    binding.gridBarDividerMid.setBackgroundColor(divColor)
    binding.gridEditDivider.setBackgroundColor(divColor)
    binding.gridSettingsDivider.setBackgroundColor(divColor)

    val snapOn = project.grid.snap
    val editOn = binding.canvasStage.gridEditMode
    val txtPri = ThemeManager.textPrimary(dark)
    val danger = ThemeManager.dangerColor(dark)

    binding.btnGridMagnet.background = if (snapOn) makeGridBlueActiveDrawable() else null
    binding.btnGridMagnet.setColorFilter(if (snapOn) blue else txtPri)

    binding.btnGridEditToggle.background = if (editOn) makeGridBlueActiveDrawable() else null
    binding.btnGridEditToggle.setColorFilter(if (editOn) blue else txtPri)

    binding.gridEditDivider.visibility = if (editOn) View.VISIBLE else View.GONE
    binding.gridEditControlsGroup.visibility = if (editOn) View.VISIBLE else View.GONE

    if (editOn) {
        val hasH = project.grid.hGuides.isNotEmpty()
        val hasV = project.grid.vGuides.isNotEmpty()

        // Replace cluttered +H/-H/+V/-V buttons with the compact bottom-docked Sliders popup
        binding.btnGridAddH.visibility = View.GONE
        binding.btnGridSubH.visibility = View.GONE
        binding.btnGridAddV.visibility = View.GONE
        binding.btnGridSubV.visibility = View.GONE

        val advOn = cachedAdvancedGridTool ?: AppSettingsStore.get(this).advancedGridTool.also {
            cachedAdvancedGridTool = it
        }
        // ×H, ×V, Grid/Cols-Rows, and POS moved cleanly into the unified tabbed Settings bottom sheet
        binding.btnGridClearH.visibility = View.GONE
        binding.btnGridClearV.visibility = View.GONE
        binding.btnGridCount.visibility = View.GONE
        binding.btnGridPos.visibility = View.GONE
        binding.btnGridDelGuide.background = null
        binding.btnGridDelGuide.setColorFilter(danger)
        binding.btnGridDelGuide.alpha = if (binding.canvasStage.selectedGuideIndex >= 0) 1f else 0.45f
        binding.btnGridDelGuide.visibility = if (advOn) View.GONE else View.VISIBLE
        binding.btnGridSettings.background = null
        binding.btnGridSettings.setColorFilter(txtPri)
    }
}

internal fun MainActivity.showGuidePositionDialogImpl() {
    val curPos = binding.canvasStage.getSelectedGuidePosition()
    if (curPos == null) {
        Toast.makeText(this, "Tap a guide line on canvas first", Toast.LENGTH_SHORT).show()
        return
    }
    val dark = ThemeManager.isDark(this)
    val initPct = (curPos * 100f).roundToInt().coerceIn(1, 99)
    var curPct = initPct
    var committed = false

    val root = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(12), dp(18), dp(8))
    }
    val tvVal = TextView(this).apply {
        val axis = if (binding.canvasStage.selectedGuideIsHorizontal) "Horizontal Guide" else "Vertical Guide"
        text = "$axis : $curPct%"
        textSize = 13f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(ThemeManager.textPrimary(dark))
        setPadding(0, 0, 0, dp(8))
    }
    val row = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    val sb = SeekBar(this).apply {
        max = 98
        progress = curPct - 1
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        ThemeManager.applySeekBarTheme(this, dark)
    }
    fun applyPct(p: Int) {
        curPct = p.coerceIn(1, 99)
        val axis = if (binding.canvasStage.selectedGuideIsHorizontal) "Horizontal Guide" else "Vertical Guide"
        tvVal.text = "$axis : $curPct%"
        sb.progress = curPct - 1
        binding.canvasStage.setSelectedGuidePosition(curPct / 100f)
    }
    val btnMinus = TextView(this).apply {
        text = "−"
        textSize = 16f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(ThemeManager.textPrimary(dark))
        gravity = Gravity.CENTER
        background = ThemeManager.circleButtonDrawable(this@showGuidePositionDialogImpl, dark)
        ThemeManager.styleOutlineCircleView(this)
        layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
        setOnClickListener { applyPct(curPct - 1) }
    }
    val btnPlus = TextView(this).apply {
        text = "+"
        textSize = 16f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(ThemeManager.textPrimary(dark))
        gravity = Gravity.CENTER
        background = ThemeManager.circleButtonDrawable(this@showGuidePositionDialogImpl, dark)
        ThemeManager.styleOutlineCircleView(this)
        layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
        setOnClickListener { applyPct(curPct + 1) }
    }
    sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
            if (fromUser) applyPct(p + 1)
        }
        override fun onStartTrackingTouch(s: SeekBar?) = Unit
        override fun onStopTrackingTouch(s: SeekBar?) = Unit
    })
    row.addView(btnMinus)
    row.addView(sb)
    row.addView(btnPlus)
    root.addView(tvVal)
    root.addView(row)

    val scaffold = ThemeManager.buildUnifiedPopupScaffold(
        context = this,
        title = "Guide Position",
        footerActions = listOf(
            ThemeManager.PopupFooterAction("CANCEL", ThemeManager.accentPrimary(dark)) { d ->
                binding.canvasStage.setSelectedGuidePosition(curPos)
                d.dismiss()
            },
            ThemeManager.PopupFooterAction("OK", ThemeManager.accentPrimary(dark)) { d ->
                committed = true
                d.dismiss()
            }
        )
    ) { body, _ ->
        root.setPadding(dp(2), dp(4), dp(2), dp(4))
        body.addView(root)
    }
    scaffold.dialog.setOnDismissListener {
        if (!committed) binding.canvasStage.setSelectedGuidePosition(curPos)
    }
    scaffold.dialog.show()
}

internal fun MainActivity.showGuideCountDialogImpl() {
    val dark = ThemeManager.isDark(this)
    val maxGuides = 500
    var hCount = project.grid.hGuides.size.coerceIn(0, maxGuides)
    var vCount = project.grid.vGuides.size.coerceIn(0, maxGuides)

    val root = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(10), dp(18), dp(6))
    }

    fun makeStepper(label: String, initial: Int, onChange: (Int) -> Unit): Pair<LinearLayout, (Int) -> Unit> {
        var count = initial.coerceIn(0, maxGuides)
        var syncing = false
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(10))
        }
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6))
        }
        val tv = TextView(this).apply {
            text = label
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ThemeManager.textPrimary(dark))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val etCount = EditText(this).apply {
            setText(count.toString())
            inputType = InputType.TYPE_CLASS_NUMBER
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ThemeManager.textPrimary(dark))
            gravity = Gravity.CENTER
            isSingleLine = true
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = ThemeManager.pillDrawable(this@showGuideCountDialogImpl, dark, active = false, radiusDp = 8)
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(32)).apply {
                marginEnd = dp(6)
            }
        }
        val sb = SeekBar(this).apply {
            max = maxGuides
            progress = count
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            ThemeManager.applySeekBarTheme(this, dark)
        }
        fun update(v: Int, syncText: Boolean = true) {
            count = v.coerceIn(0, maxGuides)
            syncing = true
            sb.progress = count
            if (syncText && etCount.text?.toString() != count.toString()) {
                etCount.setText(count.toString())
                etCount.setSelection(etCount.text.length)
            }
            syncing = false
            onChange(count)
        }
        val btnClearAxis = TextView(this).apply {
            text = "×"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ThemeManager.dangerColor(dark))
            gravity = Gravity.CENTER
            background = ThemeManager.pillDrawable(this@showGuideCountDialogImpl, dark, active = false, radiusDp = 8)
            layoutParams = LinearLayout.LayoutParams(dp(32), dp(32))
            setOnClickListener { update(0) }
        }
        topRow.addView(tv)
        topRow.addView(etCount)
        topRow.addView(btnClearAxis)

        etCount.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (syncing) return
                val parsed = s?.toString()?.trim()?.toIntOrNull() ?: return
                val clamped = parsed.coerceIn(0, maxGuides)
                if (clamped != parsed) {
                    update(clamped, syncText = true)
                } else {
                    update(clamped, syncText = false)
                }
            }
        })

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnMinus = TextView(this).apply {
            text = "−"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ThemeManager.textPrimary(dark))
            gravity = Gravity.CENTER
            background = ThemeManager.circleButtonDrawable(this@showGuideCountDialogImpl, dark)
            ThemeManager.styleOutlineCircleView(this)
            layoutParams = LinearLayout.LayoutParams(dp(32), dp(32))
            setOnClickListener { update(count - 1) }
        }
        val btnPlus = TextView(this).apply {
            text = "+"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ThemeManager.textPrimary(dark))
            gravity = Gravity.CENTER
            background = ThemeManager.circleButtonDrawable(this@showGuideCountDialogImpl, dark)
            ThemeManager.styleOutlineCircleView(this)
            layoutParams = LinearLayout.LayoutParams(dp(32), dp(32))
            setOnClickListener { update(count + 1) }
        }
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                if (fromUser && !syncing) update(p)
            }
            override fun onStartTrackingTouch(s: SeekBar?) = Unit
            override fun onStopTrackingTouch(s: SeekBar?) = Unit
        })
        row.addView(btnMinus)
        row.addView(sb)
        row.addView(btnPlus)
        col.addView(topRow)
        col.addView(row)
        return col to { v: Int -> update(v, syncText = true) }
    }

    val (hView, setH) = makeStepper("Horizontal Guides", hCount) { hCount = it }
    val (vView, setV) = makeStepper("Vertical Guides", vCount) { vCount = it }
    root.addView(hView)
    root.addView(vView)

    val quickRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, dp(4), 0, 0)
    }
    fun addQuick(lbl: String, h: Int, v: Int, isLast: Boolean = false) {
        quickRow.addView(TextView(this).apply {
            text = lbl
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(if (h == 0 && v == 0) ThemeManager.dangerColor(dark) else ThemeManager.textPrimary(dark))
            gravity = Gravity.CENTER
            isSingleLine = true
            background = ThemeManager.pillDrawable(this@showGuideCountDialogImpl, dark, active = false, radiusDp = 8)
            setPadding(dp(4), dp(7), dp(4), dp(7))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (!isLast) marginEnd = dp(5)
            }
            setOnClickListener {
                setH(h)
                setV(v)
            }
        })
    }
    addQuick("2×2", 2, 2)
    addQuick("3×3", 3, 3)
    addQuick("4×4", 4, 4)
    addQuick("5×5", 5, 5)
    addQuick("Clear", 0, 0, isLast = true)
    root.addView(quickRow)

    val scaffold = ThemeManager.buildUnifiedPopupScaffold(
        context = this,
        title = "Guide Count",
        footerActions = listOf(
            ThemeManager.PopupFooterAction("CANCEL", ThemeManager.accentPrimary(dark)) { d ->
                d.dismiss()
            },
            ThemeManager.PopupFooterAction("OK", ThemeManager.accentPrimary(dark)) { d ->
                d.dismiss()
                binding.canvasStage.applyGuideCount(hCount, vCount)
            }
        )
    ) { body, _ ->
        root.setPadding(dp(2), dp(4), dp(2), dp(4))
        body.addView(root)
    }
    scaffold.dialog.show()
}

internal var cachedAdvancedGridTool: Boolean? = null

internal fun MainActivity.applyAppSettingsImpl(settings: AppSettingsData) {
    cachedAdvancedGridTool = settings.advancedGridTool
    binding.canvasStage.advancedGridTool = settings.advancedGridTool
    binding.canvasStage.cutoutHighContrastAnts = settings.cutoutHighContrastAnts
    binding.canvasStage.dragToSelectEnabled = settings.dragToSelectEnabled
    binding.canvasStage.rotationSnapEnabled = settings.rotationSnapEnabled
    if (isLayersDrawerInitialized) {
        layersDrawerController.setMarkToSelectEnabled(settings.markToSelectEnabled)
    }
    rebuildFooterTabs(settings)
    applyMainToolsLayout()

    if (!isTabVisibleInFooter(activeTab, settings)) {
        activeTab = fallbackVisibleFooterTab(settings, preferred = lastNonEffectsTab)
        lastNonEffectsTab = activeTab
        syncTabHighlight()
        if (isOptionExpandInitialized && !optionExpandController.isOpen()) {
            renderBottomOptionsStrip()
        }
    }
    syncGridOverlayState()
}

internal fun MainActivity.syncGridOverlayStateImpl() {
    if (!isBindingInitialized) return
    val hasRulers = project.grid.advancedGrid.rulers
    if (!project.grid.enabled && !hasRulers && binding.gridOverlayView.visibility != View.VISIBLE) return
    val advancedGrid = cachedAdvancedGridTool ?: AppSettingsStore.get(this).advancedGridTool.also {
        cachedAdvancedGridTool = it
    }
    val metrics = binding.canvasStage.getViewportMetrics()
    val dark = ThemeManager.isDark(this)
    binding.gridOverlayView.updateState(
        grid = project.grid,
        advancedGridTool = advancedGrid,
        stageLeft = metrics[0],
        stageTop = metrics[1],
        baseScale = metrics[2],
        artboardWidth = metrics[3],
        artboardHeight = metrics[4],
        guideHighlightColor = ThemeManager.accentPrimary(dark),
        isDark = dark
    )
}



/**
 * Bottom-docked, compact & symmetrical popup for controlling Grid guides / columns & rows
 * (with theme-matched Sync toggle, +/- steppers, Normal Grid +H/-H/xH/+V/-V/xV quick controls,
 * presets, and Reset) without covering the artboard so grid lines stay clearly visible above it.
 */
internal fun MainActivity.showGridSlidersBottomPopup(initialTab: Int = 0) {
    val dark = ThemeManager.isDark(this)
    val advOn = cachedAdvancedGridTool ?: AppSettingsStore.get(this).advancedGridTool.also {
        cachedAdvancedGridTool = it
    }
    val bgCard = ThemeManager.cardBg(dark)
    val txtPri = ThemeManager.textPrimary(dark)
    val txtSec = ThemeManager.textSecondary(dark)
    val danger = ThemeManager.dangerColor(dark)
    val topRadius = dp(18).toFloat()

    val card = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(4), dp(16), dp(14))
        background = GradientDrawable().apply {
            setColor(bgCard)
            cornerRadii = floatArrayOf(topRadius, topRadius, topRadius, topRadius, 0f, 0f, 0f, 0f)
            setStroke(dp(1), ThemeManager.dividerColor(dark))
        }
    }

    // Drag handle bar with smooth drag-to-close gesture
    val handleWrap = android.widget.FrameLayout(this).apply {
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(22)
        )
    }
    val handle = View(this).apply {
        background = GradientDrawable().apply {
            setColor(ThemeManager.dividerColor(dark))
            cornerRadius = dp(2).toFloat()
        }
        layoutParams = android.widget.FrameLayout.LayoutParams(dp(40), dp(4)).apply {
            gravity = Gravity.CENTER
        }
    }
    handleWrap.addView(handle)
    card.addView(handleWrap)

    // Pinned header row: Title + Reset + DONE
    val hdr = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, 0, 0, dp(8))
    }
    val tvTitle = TextView(this).apply {
        text = if (advOn) "Advance Grid & Snap" else "Grid & Snap"
        textSize = 14f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(txtPri)
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
    }
    val btnClose = TextView(this).apply {
        text = "DONE"
        textSize = 11.5f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(txtPri)
        setPadding(dp(12), dp(5), dp(12), dp(5))
        background = ThemeManager.pillDrawable(this@showGridSlidersBottomPopup, dark, active = true, radiusDp = 8)
    }
    hdr.addView(tvTitle)
    hdr.addView(btnClose)
    card.addView(hdr)

    // Segmented section tab strip: Count | Position/Mode | Snap | Style | Switch
    val tabLabels = if (advOn) {
        listOf("Count", "Mode", "Snap", "Style", "Switch")
    } else {
        listOf("Count", "Position", "Snap", "Style", "Switch")
    }
    val tabBar = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(3), dp(3), dp(3), dp(3))
        background = GradientDrawable().apply {
            setColor(ThemeManager.panelSecondaryBg(dark))
            cornerRadius = dp(10).toFloat()
            setStroke(dp(1), ThemeManager.borderColor(dark))
        }
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(10) }
    }

    val tabViews = ArrayList<TextView>(tabLabels.size)
    val sectionContainers = ArrayList<LinearLayout>(tabLabels.size)

    val bodyScroll = android.widget.ScrollView(this).apply {
        isVerticalScrollBarEnabled = false
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(255)
        )
    }
    val bodyStack = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
    }
    bodyScroll.addView(bodyStack)

    var activeTab = initialTab.coerceIn(0, tabLabels.lastIndex)
    fun selectTab(i: Int) {
        activeTab = i
        tabViews.forEachIndexed { idx, tv ->
            val on = idx == i
            tv.background = if (on) ThemeManager.pillDrawable(this, dark, active = true, radiusDp = 8) else null
            tv.setTextColor(if (on) txtPri else txtSec)
        }
        sectionContainers.forEachIndexed { idx, c ->
            c.visibility = if (idx == i) View.VISIBLE else View.GONE
        }
        bodyScroll.scrollTo(0, 0)
    }

    tabLabels.forEachIndexed { idx, label ->
        val tv = TextView(this).apply {
            text = label
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            isSingleLine = true
            setPadding(dp(2), dp(8), dp(2), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (idx != tabLabels.lastIndex) marginEnd = dp(3)
            }
            setOnClickListener { selectTab(idx) }
        }
        tabViews.add(tv)
        tabBar.addView(tv)

        val sec = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (idx == activeTab) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        sectionContainers.add(sec)
        bodyStack.addView(sec)
    }
    card.addView(tabBar)
    card.addView(bodyScroll)

    var syncing = false

    fun addToggleRowTo(
        parent: LinearLayout,
        label: String,
        initial: Boolean,
        onToggle: (Boolean) -> Unit
    ): com.google.android.material.switchmaterial.SwitchMaterial {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(4), dp(8), dp(4))
            background = ThemeManager.pillDrawable(this@showGridSlidersBottomPopup, dark, active = false, radiusDp = 10)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        row.addView(TextView(this).apply {
            text = label
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(txtPri)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        val sw = com.google.android.material.switchmaterial.SwitchMaterial(this).apply {
            isChecked = initial
            ThemeManager.applySwitchTheme(this, dark)
            setOnCheckedChangeListener { _, checked ->
                if (!syncing) onToggle(checked)
            }
        }
        row.addView(sw)
        parent.addView(row)
        return sw
    }

    fun addSliderRowTo(
        parent: LinearLayout,
        label: String,
        minVal: Int,
        maxVal: Int,
        initialVal: Int,
        suffix: String,
        enabled: Boolean = true,
        onChange: (Int) -> Unit
    ): (Int) -> Unit {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            alpha = if (enabled) 1f else 0.45f
            setPadding(0, dp(2), 0, dp(6))
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), 0, dp(2), dp(2))
        }
        val tvLbl = TextView(this).apply {
            text = label
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(txtSec)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tvVal = TextView(this).apply {
            text = "$initialVal$suffix"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(txtPri)
        }
        top.addView(tvLbl)
        top.addView(tvVal)

        val ctrlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val sb = SeekBar(this).apply {
            isEnabled = enabled
            max = (maxVal - minVal).coerceAtLeast(1)
            progress = initialVal.coerceIn(minVal, maxVal) - minVal
            ThemeManager.applySeekBarTheme(this, dark)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        fun makeStepBtn(symbol: String, delta: Int) = TextView(this).apply {
            text = symbol
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(txtPri)
            gravity = Gravity.CENTER
            isEnabled = enabled
            background = ThemeManager.circleButtonDrawable(this@showGridSlidersBottomPopup, dark)
            ThemeManager.styleOutlineCircleView(this)
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30)).apply {
                if (delta < 0) marginEnd = dp(6) else marginStart = dp(6)
            }
            setOnClickListener {
                if (!enabled) return@setOnClickListener
                val cur = minVal + sb.progress
                val next = (cur + delta).coerceIn(minVal, maxVal)
                if (next != cur) {
                    sb.progress = next - minVal
                    tvVal.text = "$next$suffix"
                    if (!syncing) onChange(next)
                }
            }
        }
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val v = minVal + progress
                tvVal.text = "$v$suffix"
                if (fromUser && !syncing && enabled) onChange(v)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
        ctrlRow.addView(makeStepBtn("−", -1))
        ctrlRow.addView(sb)
        ctrlRow.addView(makeStepBtn("+", 1))

        wrap.addView(top)
        wrap.addView(ctrlRow)
        parent.addView(wrap)
        return { v: Int ->
            val cl = v.coerceIn(minVal, maxVal)
            sb.progress = cl - minVal
            tvVal.text = "$cl$suffix"
        }
    }

    val secCount = sectionContainers[0]
    val secPosOrMode = sectionContainers[1]
    val secSnap = sectionContainers[2]
    val secStyle = sectionContainers[3]
    val secSwitch = sectionContainers[4]

    // Helper: push live snap settings to stage
    fun updateSnap(transform: (com.tzerone.tzphotoedit.model.AppSettingsData) -> com.tzerone.tzphotoedit.model.AppSettingsData) {
        val next = AppSettingsStore.update(this, transform)
        applyAppSettingsImpl(next)
        project = project.copy(grid = project.grid.copy(snap = next.snapEnabled))
        binding.canvasStage.project = project
        binding.canvasStage.grid = project.grid
        syncFloatingGridBar()
    }

    // Populate Snap section (shared cleanly by both Normal & Advance Grid)
    val curS = AppSettingsStore.get(this)
    val swSnapOn = addToggleRowTo(secSnap, "Snap Enabled", curS.snapEnabled) { c -> updateSnap { it.copy(snapEnabled = c) } }
    val swArtSnap = addToggleRowTo(secSnap, "Snap to Artboard", curS.artboardSnapEnabled) { c -> updateSnap { it.copy(artboardSnapEnabled = c) } }
    val swPosSnap = addToggleRowTo(secSnap, "Position Snap", curS.positionSnapEnabled) { c -> updateSnap { it.copy(positionSnapEnabled = c) } }
    val swRotSnap = addToggleRowTo(secSnap, "Rotation Snap", curS.rotationSnapEnabled) { c -> updateSnap { it.copy(rotationSnapEnabled = c) } }
    val setSnapFieldUi = addSliderRowTo(secSnap, "Magnetic Field", 4, 40, curS.defaultMagneticField.coerceIn(4, 40), " px") { v ->
        updateSnap { it.copy(defaultMagneticField = v) }
    }

    val dlg = android.app.Dialog(this).apply {
        requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        setContentView(card)
        setCanceledOnTouchOutside(false)
    }

    var currentAdvOn = advOn

    // Build separate Normal & Advance sub-containers inside shared tabs so switching is INSTANT with zero flicker
    fun makeSubWrap() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
    }
    val advCountWrap = makeSubWrap()
    val normCountWrap = makeSubWrap()
    secCount.addView(advCountWrap)
    secCount.addView(normCountWrap)

    val advModeWrap = makeSubWrap()
    val normPosWrap = makeSubWrap()
    secPosOrMode.addView(advModeWrap)
    secPosOrMode.addView(normPosWrap)

    val advStyleWrap = makeSubWrap()
    val normStyleWrap = makeSubWrap()
    secStyle.addView(advStyleWrap)
    secStyle.addView(normStyleWrap)

    lateinit var btnSwitchNormal: LinearLayout
    lateinit var btnSwitchAdvance: LinearLayout
    lateinit var tvSwitchNormalIc: TextView
    lateinit var tvSwitchNormalLbl: TextView
    lateinit var tvSwitchAdvanceIc: TextView
    lateinit var tvSwitchAdvanceLbl: TextView

    fun refreshSwitchUi() {
        tvTitle.text = if (currentAdvOn) "Advance Grid & Snap" else "Grid & Snap"
        tabViews[1].text = if (currentAdvOn) "Mode" else "Position"
        advCountWrap.visibility = if (currentAdvOn) View.VISIBLE else View.GONE
        normCountWrap.visibility = if (!currentAdvOn) View.VISIBLE else View.GONE
        advModeWrap.visibility = if (currentAdvOn) View.VISIBLE else View.GONE
        normPosWrap.visibility = if (!currentAdvOn) View.VISIBLE else View.GONE
        advStyleWrap.visibility = if (currentAdvOn) View.VISIBLE else View.GONE
        normStyleWrap.visibility = if (!currentAdvOn) View.VISIBLE else View.GONE

        btnSwitchNormal.background = if (!currentAdvOn) ThemeManager.pillDrawable(this, dark, active = true, radiusDp = 9) else null
        tvSwitchNormalIc.setTextColor(if (!currentAdvOn) txtPri else txtSec)
        tvSwitchNormalLbl.setTextColor(if (!currentAdvOn) txtPri else txtSec)
        btnSwitchAdvance.background = if (currentAdvOn) ThemeManager.pillDrawable(this, dark, active = true, radiusDp = 9) else null
        tvSwitchAdvanceIc.setTextColor(if (currentAdvOn) txtPri else txtSec)
        tvSwitchAdvanceLbl.setTextColor(if (currentAdvOn) txtPri else txtSec)
    }

    // Zero-flicker in-place mode switch: popup stays open, grid lines never disappear
    fun switchGridMode(toAdvance: Boolean) {
        if (currentAdvOn == toAdvance) return
        currentAdvOn = toAdvance
        cachedAdvancedGridTool = toAdvance
        val nextGrid = project.grid.copy(enabled = true)
        project = project.copy(grid = nextGrid)
        binding.canvasStage.advancedGridTool = toAdvance
        binding.canvasStage.project = project
        binding.canvasStage.grid = nextGrid
        val updated = AppSettingsStore.update(this) { it.copy(advancedGridTool = toAdvance) }
        applyAppSettingsImpl(updated)
        syncGridOverlayState()
        syncFloatingGridBar()
        refreshSwitchUi()
    }

    // Compact, symmetrical Switch tab (single segmented 2-button pill — no big cards, no duplicate button)
    run {
        val segWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(3), dp(3), dp(3), dp(3))
            background = GradientDrawable().apply {
                setColor(ThemeManager.panelSecondaryBg(dark))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), ThemeManager.borderColor(dark))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        btnSwitchNormal = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(12), dp(8), dp(12))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(3)
            }
            tvSwitchNormalIc = TextView(this@showGridSlidersBottomPopup).apply {
                text = "▦"
                textSize = 17f
                gravity = Gravity.CENTER
            }
            tvSwitchNormalLbl = TextView(this@showGridSlidersBottomPopup).apply {
                text = "Normal Grid"
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                isSingleLine = true
                setPadding(0, dp(4), 0, 0)
            }
            addView(tvSwitchNormalIc)
            addView(tvSwitchNormalLbl)
            setOnClickListener { switchGridMode(false) }
        }
        btnSwitchAdvance = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(12), dp(8), dp(12))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            tvSwitchAdvanceIc = TextView(this@showGridSlidersBottomPopup).apply {
                text = "⊞"
                textSize = 17f
                gravity = Gravity.CENTER
            }
            tvSwitchAdvanceLbl = TextView(this@showGridSlidersBottomPopup).apply {
                text = "Advance Grid"
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                isSingleLine = true
                setPadding(0, dp(4), 0, 0)
            }
            addView(tvSwitchAdvanceIc)
            addView(tvSwitchAdvanceLbl)
            setOnClickListener { switchGridMode(true) }
        }
        segWrap.addView(btnSwitchNormal)
        segWrap.addView(btnSwitchAdvance)
        secSwitch.addView(segWrap)

        secSwitch.addView(TextView(this).apply {
            text = "One mode stays active so your grid lines never disappear. Switch freely between standard guides and the 9-mode advance grid."
            textSize = 11f
            setTextColor(txtSec)
            gravity = Gravity.CENTER
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(12), dp(12), dp(12), dp(14))
        })
    }

    // ---- ADVANCE GRID SECTIONS ----
    val cfg0 = project.grid.advancedGrid.normalized()
    lateinit var setColsUi: (Int) -> Unit
    lateinit var setRowsUi: (Int) -> Unit
    lateinit var setOpacUiAdv: (Int) -> Unit

    fun commitAdv(transform: (com.tzerone.tzphotoedit.model.AdvancedGridConfig) -> com.tzerone.tzphotoedit.model.AdvancedGridConfig) {
        val nextAdv = transform(project.grid.advancedGrid).normalized()
        val nextGrid = project.grid.copy(enabled = true, advancedGrid = nextAdv)
        project = project.copy(grid = nextGrid)
        binding.canvasStage.project = project
        binding.canvasStage.grid = nextGrid
        AppSettingsStore.update(this) { it.copy(defaultAdvancedGrid = nextAdv) }
        syncGridOverlayState()
        syncFloatingGridBar()
    }

    val swSyncAdv = addToggleRowTo(advCountWrap, "Sync Columns & Rows", cfg0.linkColsRows) { checked ->
        commitAdv { it.copy(linkColsRows = checked) }
    }
    setColsUi = addSliderRowTo(advCountWrap, "Columns", 2, 64, cfg0.cols, "") { v ->
        val linked = swSyncAdv.isChecked
        syncing = true
        if (linked) setRowsUi(v)
        syncing = false
        commitAdv { if (linked) it.copy(cols = v, rows = v) else it.copy(cols = v) }
    }
    setRowsUi = addSliderRowTo(advCountWrap, "Rows", 2, 64, cfg0.rows, "") { v ->
        val linked = swSyncAdv.isChecked
        syncing = true
        if (linked) setColsUi(v)
        syncing = false
        commitAdv { if (linked) it.copy(cols = v, rows = v) else it.copy(rows = v) }
    }
    val advPresetRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, dp(4), 0, 0)
    }
    for (p in listOf(4, 8, 12, 16, 20, 32)) {
        advPresetRow.addView(TextView(this).apply {
            text = "${p}×${p}"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(txtPri)
            gravity = Gravity.CENTER
            isSingleLine = true
            background = ThemeManager.pillDrawable(this@showGridSlidersBottomPopup, dark, active = false, radiusDp = 8)
            setPadding(dp(4), dp(7), dp(4), dp(7))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (p != 32) marginEnd = dp(4)
            }
            setOnClickListener {
                syncing = true; setColsUi(p); setRowsUi(p); syncing = false
                commitAdv { it.copy(mode = com.tzerone.tzphotoedit.model.AdvancedGridConfig.MODE_DIVISIONS, cols = p, rows = p) }
            }
        })
    }
    advCountWrap.addView(advPresetRow)

    // Mode tab (9-mode symmetrical icon grid matching Settings)
    val modes = listOf(
        Triple("▦", "Symmetrical", com.tzerone.tzphotoedit.model.AdvancedGridConfig.MODE_DIVISIONS),
        Triple("⊞", "Pixel Size", com.tzerone.tzphotoedit.model.AdvancedGridConfig.MODE_SIZE),
        Triple("△", "Isometric", com.tzerone.tzphotoedit.model.AdvancedGridConfig.MODE_ISOMETRIC),
        Triple("φ", "Golden φ", com.tzerone.tzphotoedit.model.AdvancedGridConfig.MODE_GOLDEN),
        Triple("◎", "Radial Polar", com.tzerone.tzphotoedit.model.AdvancedGridConfig.MODE_RADIAL),
        Triple("⬡", "Hexagonal", com.tzerone.tzphotoedit.model.AdvancedGridConfig.MODE_HEX),
        Triple("ƒ", "Fibonacci", com.tzerone.tzphotoedit.model.AdvancedGridConfig.MODE_FIBONACCI),
        Triple("⌖", "Perspective", com.tzerone.tzphotoedit.model.AdvancedGridConfig.MODE_PERSPECTIVE),
        Triple("⌸", "Swiss", com.tzerone.tzphotoedit.model.AdvancedGridConfig.MODE_SWISS)
    )
    val modeViews = ArrayList<Triple<String, LinearLayout, Pair<TextView, TextView>>>(9)
    fun refreshModePills(activeMode: String) {
        for ((mId, cell, tvs) in modeViews) {
            val on = mId == activeMode
            cell.background = ThemeManager.pillDrawable(this, dark, active = on, radiusDp = 10)
            tvs.first.setTextColor(txtPri)
            tvs.second.setTextColor(if (on) txtPri else txtSec)
        }
    }
    modes.chunked(3).forEachIndexed { rowIdx, chunk ->
        val r = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = if (rowIdx < 2) dp(6) else 0 }
        }
        chunk.forEachIndexed { idx, (iconTxt, label, mId) ->
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(10), dp(4), dp(10))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx != chunk.lastIndex) marginEnd = dp(6)
                }
                setOnClickListener {
                    commitAdv { it.copy(mode = mId) }
                    refreshModePills(mId)
                }
            }
            val tvIc = TextView(this).apply {
                text = iconTxt
                textSize = 16f
                gravity = Gravity.CENTER
            }
            val tvLbl = TextView(this).apply {
                text = label
                textSize = 10.5f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                isSingleLine = true
                setPadding(0, dp(3), 0, 0)
            }
            cell.addView(tvIc)
            cell.addView(tvLbl)
            modeViews.add(Triple(mId, cell, tvIc to tvLbl))
            r.addView(cell)
        }
        advModeWrap.addView(r)
    }
    refreshModePills(cfg0.mode)

    setOpacUiAdv = addSliderRowTo(advStyleWrap, "Line Opacity", 5, 100, cfg0.opacity, "%") { v ->
        commitAdv { it.copy(opacity = v) }
    }
    addToggleRowTo(advStyleWrap, "Center Lines", cfg0.centerLines) { c -> commitAdv { it.copy(centerLines = c) } }
    addToggleRowTo(advStyleWrap, "Diagonals (X)", cfg0.diagonals) { c -> commitAdv { it.copy(diagonals = c) } }
    addToggleRowTo(advStyleWrap, "Outer Border", cfg0.border) { c -> commitAdv { it.copy(border = c) } }
    addToggleRowTo(advStyleWrap, "Safe Margin (5%)", cfg0.safeMargin) { c -> commitAdv { it.copy(safeMargin = c) } }

    // ---- NORMAL GRID SECTIONS ----
    lateinit var setHUi: (Int) -> Unit
    lateinit var setVUi: (Int) -> Unit

    fun applyNormalGuides(h: Int, v: Int) {
        binding.canvasStage.applyGuideCount(h, v)
        syncGridOverlayState()
        syncFloatingGridBar()
    }

    val swSyncNorm = addToggleRowTo(normCountWrap, "Sync Columns & Rows", true) { _ -> }
    val quickGuideRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, 0, 0, dp(6))
    }
    fun addQuickGuideBtn(label: String, isClear: Boolean = false, marginEndDp: Int = 4, onClick: () -> Unit) {
        quickGuideRow.addView(TextView(this).apply {
            text = label
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(if (isClear) danger else txtPri)
            gravity = Gravity.CENTER
            isSingleLine = true
            background = ThemeManager.pillDrawable(this@showGridSlidersBottomPopup, dark, active = false, radiusDp = 8)
            setPadding(dp(2), dp(7), dp(2), dp(7))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (marginEndDp > 0) marginEnd = dp(marginEndDp)
            }
            setOnClickListener { onClick() }
        })
    }
    addQuickGuideBtn("+H") {
        val h = (project.grid.hGuides.size + 1).coerceAtMost(50)
        val v = project.grid.vGuides.size.coerceIn(0, 50)
        syncing = true; setHUi(h); syncing = false
        applyNormalGuides(h, v)
    }
    addQuickGuideBtn("−H") {
        val h = (project.grid.hGuides.size - 1).coerceAtLeast(0)
        val v = project.grid.vGuides.size.coerceIn(0, 50)
        syncing = true; setHUi(h); syncing = false
        applyNormalGuides(h, v)
    }
    addQuickGuideBtn("×H", isClear = true, marginEndDp = 6) {
        val v = project.grid.vGuides.size.coerceIn(0, 50)
        syncing = true; setHUi(0); syncing = false
        applyNormalGuides(0, v)
    }
    addQuickGuideBtn("+V") {
        val h = project.grid.hGuides.size.coerceIn(0, 50)
        val v = (project.grid.vGuides.size + 1).coerceAtMost(50)
        syncing = true; setVUi(v); syncing = false
        applyNormalGuides(h, v)
    }
    addQuickGuideBtn("−V") {
        val h = project.grid.hGuides.size.coerceIn(0, 50)
        val v = (project.grid.vGuides.size - 1).coerceAtLeast(0)
        syncing = true; setVUi(v); syncing = false
        applyNormalGuides(h, v)
    }
    addQuickGuideBtn("×V", isClear = true, marginEndDp = 0) {
        val h = project.grid.hGuides.size.coerceIn(0, 50)
        syncing = true; setVUi(0); syncing = false
        applyNormalGuides(h, 0)
    }
    normCountWrap.addView(quickGuideRow)

    setHUi = addSliderRowTo(normCountWrap, "Rows (Horizontal)", 0, 50, project.grid.hGuides.size.coerceIn(0, 50), "") { r ->
        val c = if (swSyncNorm.isChecked) r else project.grid.vGuides.size.coerceIn(0, 50)
        syncing = true; if (swSyncNorm.isChecked) setVUi(c); syncing = false
        applyNormalGuides(r, c)
    }
    setVUi = addSliderRowTo(normCountWrap, "Columns (Vertical)", 0, 50, project.grid.vGuides.size.coerceIn(0, 50), "") { c ->
        val r = if (swSyncNorm.isChecked) c else project.grid.hGuides.size.coerceIn(0, 50)
        syncing = true; if (swSyncNorm.isChecked) setHUi(r); syncing = false
        applyNormalGuides(r, c)
    }

    val normPresetRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, dp(4), 0, 0)
    }
    for (pair in listOf("2×2" to 2, "3×3" to 3, "4×4" to 4, "5×5" to 5, "Clear" to 0)) {
        normPresetRow.addView(TextView(this).apply {
            text = pair.first
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(if (pair.second == 0) danger else txtPri)
            gravity = Gravity.CENTER
            isSingleLine = true
            background = ThemeManager.pillDrawable(this@showGridSlidersBottomPopup, dark, active = false, radiusDp = 8)
            setPadding(dp(4), dp(7), dp(4), dp(7))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (pair.second != 0) marginEnd = dp(4)
            }
            setOnClickListener {
                syncing = true; setHUi(pair.second); setVUi(pair.second); syncing = false
                applyNormalGuides(pair.second, pair.second)
            }
        })
    }
    normCountWrap.addView(normPresetRow)

    // Position tab (Normal Grid) — clean reference layout, responds to canvas guide selection
    val curGuidePos = binding.canvasStage.getSelectedGuidePosition()
    val guidePctInit = if (curGuidePos != null) (curGuidePos * 100f).roundToInt().coerceIn(1, 99) else 50
    val posLabel = if (curGuidePos != null) "Selected Guide Position" else "Guide Position (tap a guide line first)"
    val setPosUi = addSliderRowTo(normPosWrap, posLabel, 1, 99, guidePctInit, "%", enabled = curGuidePos != null) { pct ->
        binding.canvasStage.setSelectedGuidePosition(pct / 100f)
    }
    val posPresetRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        alpha = if (curGuidePos != null) 1f else 0.45f
        setPadding(0, dp(4), 0, dp(10))
    }
    for (pct in listOf(20, 25, 33, 50, 67, 75, 80)) {
        posPresetRow.addView(TextView(this).apply {
            text = "$pct%"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(txtPri)
            gravity = Gravity.CENTER
            isSingleLine = true
            background = ThemeManager.pillDrawable(this@showGridSlidersBottomPopup, dark, active = false, radiusDp = 8)
            setPadding(dp(2), dp(8), dp(2), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (pct != 80) marginEnd = dp(4)
            }
            setOnClickListener {
                if (curGuidePos == null) return@setOnClickListener
                syncing = true; setPosUi(pct); syncing = false
                binding.canvasStage.setSelectedGuidePosition(pct / 100f)
            }
        })
    }
    normPosWrap.addView(posPresetRow)
    if (curGuidePos != null) {
        normPosWrap.addView(TextView(this).apply {
            text = "Delete Selected Guide"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(danger)
            gravity = Gravity.CENTER
            background = ThemeManager.pillDrawable(this@showGridSlidersBottomPopup, dark, active = false, radiusDp = 10)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setOnClickListener {
                binding.canvasStage.deleteSelectedGuide()
                syncFloatingGridBar()
                dlg.dismiss()
            }
        })
    }

    // Style tab (Normal Grid)
    addToggleRowTo(normStyleWrap, "Custom Guide Lines", project.grid.showGuides) { c ->
        project = project.copy(grid = project.grid.copy(showGuides = c))
        binding.canvasStage.project = project
        binding.canvasStage.grid = project.grid
        syncGridOverlayState()
    }
    val setSizeUi = addSliderRowTo(normStyleWrap, "Grid Size", 8, 400, project.grid.size.coerceIn(8, 400), " px") { v ->
        project = project.copy(grid = project.grid.copy(size = v))
        binding.canvasStage.project = project
        binding.canvasStage.grid = project.grid
        AppSettingsStore.update(this) { it.copy(defaultGridSize = v) }
        syncGridOverlayState()
    }
    val setOpacUiNorm = addSliderRowTo(normStyleWrap, "Grid Opacity", 5, 100, project.grid.opacity.coerceIn(5, 100), "%") { v ->
        project = project.copy(grid = project.grid.copy(opacity = v))
        binding.canvasStage.project = project
        binding.canvasStage.grid = project.grid
        AppSettingsStore.update(this) { it.copy(defaultGridOpacity = v) }
        syncGridOverlayState()
    }

    val btnResetDefaults = TextView(this).apply {
        text = "Reset to Defaults"
        textSize = 12.5f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(danger)
        gravity = Gravity.CENTER
        background = ThemeManager.pillDrawable(this@showGridSlidersBottomPopup, dark, active = false, radiusDp = 10)
        setPadding(dp(14), dp(12), dp(14), dp(12))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        setOnClickListener {
            val confirmScaffold = ThemeManager.buildUnifiedPopupScaffold(
                context = this@showGridSlidersBottomPopup,
                title = "Reset to Defaults",
                footerActions = listOf(
                    ThemeManager.PopupFooterAction("CANCEL", txtSec) { d -> d.dismiss() },
                    ThemeManager.PopupFooterAction("RESET", danger) { d ->
                        d.dismiss()
                        if (currentAdvOn) {
                            val def = com.tzerone.tzphotoedit.model.AdvancedGridConfig()
                            syncing = true
                            swSyncAdv.isChecked = def.linkColsRows
                            setColsUi(def.cols)
                            setRowsUi(def.rows)
                            setOpacUiAdv(def.opacity)
                            swSnapOn.isChecked = true
                            swArtSnap.isChecked = true
                            swPosSnap.isChecked = true
                            swRotSnap.isChecked = true
                            setSnapFieldUi(14)
                            syncing = false
                            commitAdv { def }
                            refreshModePills(def.mode)
                        } else {
                            syncing = true
                            setHUi(3)
                            setVUi(3)
                            setSizeUi(50)
                            setOpacUiNorm(85)
                            swSnapOn.isChecked = true
                            swArtSnap.isChecked = true
                            swPosSnap.isChecked = true
                            swRotSnap.isChecked = true
                            setSnapFieldUi(14)
                            syncing = false
                            applyNormalGuides(3, 3)
                            project = project.copy(grid = project.grid.copy(size = 50, opacity = 85, showGuides = true))
                            binding.canvasStage.project = project
                            binding.canvasStage.grid = project.grid
                            syncGridOverlayState()
                        }
                        Toast.makeText(this@showGridSlidersBottomPopup, "Grid & Snap reset to defaults", Toast.LENGTH_SHORT).show()
                    }
                )
            ) { body, _ ->
                body.addView(TextView(this@showGridSlidersBottomPopup).apply {
                    text = "Reset all Grid, Guide, and Snap settings for the current mode back to their default values?"
                    textSize = 13f
                    setTextColor(txtSec)
                    setLineSpacing(dp(2).toFloat(), 1f)
                    setPadding(dp(2), dp(6), dp(2), dp(6))
                })
            }
            confirmScaffold.dialog.show()
        }
    }
    secSwitch.addView(btnResetDefaults)

    refreshSwitchUi()
        selectTab(activeTab)

    // Smooth drag-to-close on ENTIRE header area (handle bar + title bar)
    var dragStartRawY = 0f
    val headerDragListener = android.view.View.OnTouchListener { _, event ->
        when (event.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                dragStartRawY = event.rawY
                true
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                val dy = (event.rawY - dragStartRawY).coerceAtLeast(0f)
                card.translationY = dy
                true
            }
            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                val dy = (event.rawY - dragStartRawY).coerceAtLeast(0f)
                if (dy > dp(60).toFloat()) {
                    card.animate()
                        .translationY(card.height.toFloat().coerceAtLeast(dp(300).toFloat()))
                        .setDuration(150L)
                        .withEndAction { dlg.dismiss() }
                        .start()
                } else {
                    card.animate()
                        .translationY(0f)
                        .setDuration(150L)
                        .start()
                }
                true
            }
            else -> false
        }
    }
    handleWrap.setOnTouchListener(headerDragListener)
    hdr.setOnTouchListener(headerDragListener)

    btnClose.setOnClickListener { dlg.dismiss() }
    dlg.window?.apply {
        setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        decorView.setPadding(0, 0, 0, 0)
        setGravity(Gravity.BOTTOM)
        setLayout(
            android.view.WindowManager.LayoutParams.MATCH_PARENT,
            android.view.WindowManager.LayoutParams.WRAP_CONTENT
        )
        clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        addFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
        addFlags(android.view.WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED)
    }
    dlg.show()
}
