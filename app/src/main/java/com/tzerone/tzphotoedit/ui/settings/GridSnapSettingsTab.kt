package com.tzerone.tzphotoedit.ui

import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.tzerone.tzphotoedit.ui.dialogs.DialogUiHelpers
import com.tzerone.tzphotoedit.R
import com.tzerone.tzphotoedit.engine.AdvancedGridMath
import com.tzerone.tzphotoedit.engine.GridGuideMath
import com.tzerone.tzphotoedit.model.AdvancedGridConfig
import com.tzerone.tzphotoedit.model.AppSettingsData
import com.tzerone.tzphotoedit.model.AppSettingsStore
import com.tzerone.tzphotoedit.model.GridState
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Dedicated Grid tab inside Settings containing two sub-sections:
 *  - Normal Grid (standard grid overlay, custom guides, size, opacity, color)
 *  - Advance Grid (full refactored port of TZ Photo Edit.html's 9-mode Grid Engine)
 *
 * All snapping controls have been moved to the adjacent Snap tab ([buildSnapSettingsTab]).
 */
internal fun buildGridSnapSettingsTab(
    ui: SettingsTabUiContext,
    onRefreshTheme: (Boolean) -> Unit
): Pair<ScrollView, (AppSettingsData, GridState) -> Unit> {
    val context = ui.context
    val callbacks = ui.callbacks
    val dp = ui.dp
    val makeSectionLabel = ui.makeSectionLabel
    val makeSectionCard = ui.makeSectionCard
    val addSwitchRow = ui.addSwitchRow
    val makeActionButton = ui.makeActionButton
    val wrapInScrollPage = ui.wrapInScrollPage
    val themeRefreshHooks = ui.themeRefreshHooks

    // Normal Grid control references
    lateinit var swGridOverlay: TzStretchSwitch
    lateinit var swCustomGuides: TzStretchSwitch
    lateinit var gridColorSwatch: View
    lateinit var setGridSizeSlider: (Int) -> Unit
    lateinit var setGridOpacitySlider: (Int) -> Unit
    lateinit var syncGuidesCardUi: (GridState) -> Unit

    // Advance Grid control references
    lateinit var swEnableAdvEngine: TzStretchSwitch
    lateinit var syncAdvanceGridUi: (AppSettingsData, GridState) -> Unit

    var showingAdvanceSection = AppSettingsStore.get(context).advancedGridTool

    val pageGrid = wrapInScrollPage { root ->
        val curAppSettings = AppSettingsStore.get(context)
        val curGrid = callbacks.getProject().grid

        // Top segmented pill switcher: Normal Grid | Advance Grid
        val modeSwitcher = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        val btnTabNormal = TextView(context).apply {
            text = "Normal Grid"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            isSingleLine = true
            setPadding(dp(10), dp(9), dp(10), dp(9))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(4)
            }
        }
        val btnTabAdvance = TextView(context).apply {
            text = "Advance Grid"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            isSingleLine = true
            setPadding(dp(10), dp(9), dp(10), dp(9))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        modeSwitcher.addView(btnTabNormal)
        modeSwitcher.addView(btnTabAdvance)
        root.addView(modeSwitcher)

        val normalContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val advanceContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        fun refreshSubSectionSwitcher(d: Boolean) {
            modeSwitcher.background = GradientDrawable().apply {
                setColor(ThemeManager.panelSecondaryBg(d))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), ThemeManager.borderColor(d))
            }
            val activeBgN = if (!showingAdvanceSection) ThemeManager.pillDrawable(context, d, active = true, radiusDp = 9) else null
            val activeBgA = if (showingAdvanceSection) ThemeManager.pillDrawable(context, d, active = true, radiusDp = 9) else null
            btnTabNormal.background = activeBgN
            btnTabAdvance.background = activeBgA
            btnTabNormal.setTextColor(if (!showingAdvanceSection) ThemeManager.textPrimary(d) else ThemeManager.textSecondary(d))
            btnTabAdvance.setTextColor(if (showingAdvanceSection) ThemeManager.textPrimary(d) else ThemeManager.textSecondary(d))
            normalContainer.visibility = if (!showingAdvanceSection) View.VISIBLE else View.GONE
            advanceContainer.visibility = if (showingAdvanceSection) View.VISIBLE else View.GONE
        }

        btnTabNormal.setOnClickListener {
            if (!showingAdvanceSection) return@setOnClickListener
            showingAdvanceSection = false
            refreshSubSectionSwitcher(ui.isDark())
        }
        btnTabAdvance.setOnClickListener {
            if (showingAdvanceSection) return@setOnClickListener
            showingAdvanceSection = true
            refreshSubSectionSwitcher(ui.isDark())
            syncAdvanceGridUi(AppSettingsStore.get(context), callbacks.getProject().grid)
        }
        themeRefreshHooks.add { d -> refreshSubSectionSwitcher(d) }

        // =========================================================================
        // SUB-SECTION 1: NORMAL GRID (Preserved original app grid controls)
        // =========================================================================
        val normalToggleCard = makeSectionCard()
        swGridOverlay = addSwitchRow(
            normalToggleCard,
            "Normal Grid",
            "Enable standard grid overlay",
            !curAppSettings.advancedGridTool,
            false
        ) { checked ->
            if (!ui.syncingGridUi) {
                // Always keep one grid mode active: turning Normal OFF auto-enables Advance Grid
                val enableAdv = !checked
                val updatedS = AppSettingsStore.update(context) {
                    it.copy(advancedGridTool = enableAdv)
                }
                val nextG = callbacks.getProject().grid.copy(enabled = true)
                callbacks.onSettingsChanged(updatedS)
                callbacks.onUpdateGrid(nextG, false)
                ui.syncingGridUi = true
                if (swEnableAdvEngine.isChecked != updatedS.advancedGridTool) {
                    swEnableAdvEngine.setCheckedAnimatedSilently(updatedS.advancedGridTool)
                }
                ui.syncingGridUi = false
                syncAdvanceGridUi(updatedS, nextG)
            }
        }
        normalContainer.addView(normalToggleCard)

        normalContainer.addView(makeSectionLabel("GUIDES OVERLAY"))
        val customGuidesToggleCard = makeSectionCard()
        swCustomGuides = addSwitchRow(
            customGuidesToggleCard,
            "Custom Guide Lines",
            "Display draggable horizontal & vertical guides",
            curGrid.showGuides,
            false
        ) { checked ->
            if (!ui.syncingGridUi) {
                callbacks.onUpdateGrid(callbacks.getProject().grid.copy(showGuides = checked), false)
            }
        }
        normalContainer.addView(customGuidesToggleCard)

        normalContainer.addView(makeSectionLabel("GUIDES, COUNT & POSITION"))
        val guidesCard = makeSectionCard()
        var guideSelHoriz = true
        var guideSelIdx = 0

        val axisRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(8), dp(2), dp(8))
        }
        fun applyGuideUpdate(nextGrid: GridState, nh: Boolean, ni: Int) {
            guideSelHoriz = nh
            guideSelIdx = ni
            callbacks.onUpdateGrid(nextGrid, true)
            syncGuidesCardUi(nextGrid)
            ui.syncingGridUi = true
            swGridOverlay.setCheckedSilently(nextGrid.enabled)
            swCustomGuides.setCheckedSilently(nextGrid.showGuides)
            ui.syncingGridUi = false
        }
        fun makeGuideAxisChip(label: String, isDanger: Boolean = false, marginEndDp: Int = 4, onTap: () -> Unit): TextView {
            return TextView(context).apply {
                text = label
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                isSingleLine = true
                setPadding(dp(4), dp(6), dp(4), dp(6))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(marginEndDp)
                }
                setOnClickListener { onTap() }
            }.also { tv ->
                themeRefreshHooks.add { d ->
                    tv.background = ThemeManager.pillDrawable(context, d, active = false, radiusDp = 8)
                    tv.setTextColor(if (isDanger) ThemeManager.dangerColor(d) else ThemeManager.textPrimary(d))
                }
            }
        }
        val btnAxisAddH = makeGuideAxisChip("+H") {
            val g = callbacks.getProject().grid
            val (ng, nh, ni) = GridGuideMath.applyAxisCount(g, true, g.hGuides.size + 1, true, g.hGuides.size)
            applyGuideUpdate(ng, nh, ni)
        }
        val btnAxisSubH = makeGuideAxisChip("-H") {
            val g = callbacks.getProject().grid
            if (g.hGuides.isEmpty()) return@makeGuideAxisChip
            val (ng, nh, ni) = GridGuideMath.applyAxisCount(g, true, g.hGuides.size - 1, guideSelHoriz, guideSelIdx)
            applyGuideUpdate(ng, nh, ni)
        }
        val btnAxisClearH = makeGuideAxisChip("×H", isDanger = true) {
            val g = callbacks.getProject().grid
            if (g.hGuides.isEmpty()) return@makeGuideAxisChip
            val (ng, nh, ni) = GridGuideMath.clearAxis(g, true, guideSelHoriz, guideSelIdx)
            applyGuideUpdate(ng, nh, ni)
        }
        val btnAxisAddV = makeGuideAxisChip("+V") {
            val g = callbacks.getProject().grid
            val (ng, nh, ni) = GridGuideMath.applyAxisCount(g, false, g.vGuides.size + 1, false, g.vGuides.size)
            applyGuideUpdate(ng, nh, ni)
        }
        val btnAxisSubV = makeGuideAxisChip("-V") {
            val g = callbacks.getProject().grid
            if (g.vGuides.isEmpty()) return@makeGuideAxisChip
            val (ng, nh, ni) = GridGuideMath.applyAxisCount(g, false, g.vGuides.size - 1, guideSelHoriz, guideSelIdx)
            applyGuideUpdate(ng, nh, ni)
        }
        val btnAxisClearV = makeGuideAxisChip("×V", isDanger = true, marginEndDp = 0) {
            val g = callbacks.getProject().grid
            if (g.vGuides.isEmpty()) return@makeGuideAxisChip
            val (ng, nh, ni) = GridGuideMath.clearAxis(g, false, guideSelHoriz, guideSelIdx)
            applyGuideUpdate(ng, nh, ni)
        }
        axisRow.addView(btnAxisAddH)
        axisRow.addView(btnAxisSubH)
        axisRow.addView(btnAxisClearH)
        axisRow.addView(btnAxisAddV)
        axisRow.addView(btnAxisSubV)
        axisRow.addView(btnAxisClearV)
        guidesCard.addView(axisRow)

        val axisDiv = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
        }
        guidesCard.addView(axisDiv)
        themeRefreshHooks.add { d -> axisDiv.setBackgroundColor(ThemeManager.dividerColor(d)) }

        fun addCountBlock(label: String, isHorizontal: Boolean): (Int) -> Unit {
            val sliderCap = 50
            val box = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(2), dp(8), dp(2), dp(8))
            }
            val top = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val tvLbl = TextView(context).apply {
                text = label
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val etCnt = EditText(context).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                isSingleLine = true
                setPadding(dp(6), dp(2), dp(6), dp(2))
                layoutParams = LinearLayout.LayoutParams(dp(54), dp(28))
            }
            top.addView(tvLbl)
            top.addView(etCnt)

            val sbRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, 0)
            }
            val sb = SeekBar(context).apply {
                max = sliderCap
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            fun commitCount(raw: Int, updateText: Boolean) {
                val g = callbacks.getProject().grid
                val c = raw.coerceIn(0, GridGuideMath.MAX_GUIDE_COUNT)
                val (ng, nh, ni) = GridGuideMath.applyAxisCount(g, isHorizontal, c, guideSelHoriz, guideSelIdx)
                ui.syncingGridUi = true
                sb.progress = c.coerceAtMost(sliderCap)
                if (updateText && etCnt.text?.toString() != c.toString()) {
                    etCnt.setText(c.toString())
                    etCnt.setSelection(etCnt.text.length)
                }
                ui.syncingGridUi = false
                applyGuideUpdate(ng, nh, ni)
            }
            val btnM = TextView(context).apply {
                text = "−"
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
                setOnClickListener {
                    val g = callbacks.getProject().grid
                    val cur = if (isHorizontal) g.hGuides.size else g.vGuides.size
                    commitCount(cur - 1, true)
                }
            }
            val btnP = TextView(context).apply {
                text = "+"
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
                setOnClickListener {
                    val g = callbacks.getProject().grid
                    val cur = if (isHorizontal) g.hGuides.size else g.vGuides.size
                    commitCount(cur + 1, true)
                }
            }
            etCnt.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    if (ui.syncingGridUi) return
                    val parsed = s?.toString()?.trim()?.toIntOrNull() ?: return
                    val clamped = parsed.coerceIn(0, GridGuideMath.MAX_GUIDE_COUNT)
                    commitCount(clamped, updateText = (clamped != parsed))
                }
            })
            sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser && !ui.syncingGridUi) commitCount(p, true)
                }
                override fun onStartTrackingTouch(s: SeekBar?) = Unit
                override fun onStopTrackingTouch(s: SeekBar?) = Unit
            })
            sbRow.addView(btnM)
            sbRow.addView(sb)
            sbRow.addView(btnP)
            box.addView(top)
            box.addView(sbRow)
            guidesCard.addView(box)

            val div = View(context).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
            }
            guidesCard.addView(div)

            themeRefreshHooks.add { d ->
                tvLbl.setTextColor(ThemeManager.textPrimary(d))
                etCnt.setTextColor(ThemeManager.textPrimary(d))
                etCnt.background = ThemeManager.pillDrawable(context, d, active = false, radiusDp = 8)
                btnM.setTextColor(ThemeManager.textPrimary(d))
                btnM.background = ThemeManager.circleButtonDrawable(context, d)
                ThemeManager.styleOutlineCircleView(btnM)
                btnP.setTextColor(ThemeManager.textPrimary(d))
                btnP.background = ThemeManager.circleButtonDrawable(context, d)
                ThemeManager.styleOutlineCircleView(btnP)
                ThemeManager.applySeekBarTheme(sb, d)
                div.setBackgroundColor(ThemeManager.dividerColor(d))
            }

            return { actualCount: Int ->
                val clamped = actualCount.coerceIn(0, GridGuideMath.MAX_GUIDE_COUNT)
                sb.progress = clamped.coerceAtMost(sliderCap)
                if (etCnt.text?.toString() != clamped.toString()) {
                    etCnt.setText(clamped.toString())
                }
            }
        }

        val setHCountUi = addCountBlock("Horizontal Count", true)
        val setVCountUi = addCountBlock("Vertical Count", false)

        // Active Guide Pos block
        val posBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2), dp(8), dp(2), dp(8))
        }
        val posTop = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tvPosLbl = TextView(context).apply {
            text = "Pos"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnPrevG = TextView(context).apply {
            text = "‹"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(26), dp(24)).apply { marginEnd = dp(4) }
            setOnClickListener {
                val g = callbacks.getProject().grid
                val (nh, ni) = GridGuideMath.stepGuideSelection(g, guideSelHoriz, guideSelIdx, -1)
                guideSelHoriz = nh
                guideSelIdx = ni
                syncGuidesCardUi(g)
            }
        }
        val btnNextG = TextView(context).apply {
            text = "›"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(26), dp(24)).apply { marginEnd = dp(6) }
            setOnClickListener {
                val g = callbacks.getProject().grid
                val (nh, ni) = GridGuideMath.stepGuideSelection(g, guideSelHoriz, guideSelIdx, +1)
                guideSelHoriz = nh
                guideSelIdx = ni
                syncGuidesCardUi(g)
            }
        }
        val tvPosPct = TextView(context).apply {
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
        }
        posTop.addView(tvPosLbl)
        posTop.addView(btnPrevG)
        posTop.addView(btnNextG)
        posTop.addView(tvPosPct)

        val posSbRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, 0)
        }
        val sbPos = SeekBar(context).apply {
            max = 98
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        fun applyPosPct(pct: Int) {
            val g = callbacks.getProject().grid
            val (nh, ni) = GridGuideMath.normalizeActiveGuide(g, guideSelHoriz, guideSelIdx)
            guideSelHoriz = nh
            guideSelIdx = ni
            val ng = GridGuideMath.updateGuidePositionPct(g, nh, ni, pct)
            if (ng !== g) applyGuideUpdate(ng, nh, ni)
        }
        val btnPosM = TextView(context).apply {
            text = "−"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
            setOnClickListener {
                val pct = GridGuideMath.activeGuidePositionPct(callbacks.getProject().grid, guideSelHoriz, guideSelIdx)
                    ?: return@setOnClickListener
                applyPosPct(pct - 1)
            }
        }
        val btnPosP = TextView(context).apply {
            text = "+"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
            setOnClickListener {
                val pct = GridGuideMath.activeGuidePositionPct(callbacks.getProject().grid, guideSelHoriz, guideSelIdx)
                    ?: return@setOnClickListener
                applyPosPct(pct + 1)
            }
        }
        sbPos.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                if (fromUser && !ui.syncingGridUi) applyPosPct(p + 1)
            }
            override fun onStartTrackingTouch(s: SeekBar?) = Unit
            override fun onStopTrackingTouch(s: SeekBar?) = Unit
        })
        posSbRow.addView(btnPosM)
        posSbRow.addView(sbPos)
        posSbRow.addView(btnPosP)
        posBox.addView(posTop)
        posBox.addView(posSbRow)
        guidesCard.addView(posBox)

        themeRefreshHooks.add { d ->
            tvPosLbl.setTextColor(ThemeManager.textPrimary(d))
            tvPosPct.setTextColor(ThemeManager.textPrimary(d))
            btnPrevG.setTextColor(ThemeManager.textPrimary(d))
            btnPrevG.background = ThemeManager.pillDrawable(context, d, active = false, radiusDp = 6)
            btnNextG.setTextColor(ThemeManager.textPrimary(d))
            btnNextG.background = ThemeManager.pillDrawable(context, d, active = false, radiusDp = 6)
            btnPosM.setTextColor(ThemeManager.textPrimary(d))
            btnPosM.background = ThemeManager.circleButtonDrawable(context, d)
            ThemeManager.styleOutlineCircleView(btnPosM)
            btnPosP.setTextColor(ThemeManager.textPrimary(d))
            btnPosP.background = ThemeManager.circleButtonDrawable(context, d)
            ThemeManager.styleOutlineCircleView(btnPosP)
            ThemeManager.applySeekBarTheme(sbPos, d)
        }

        syncGuidesCardUi = { g ->
            val wasSync = ui.syncingGridUi
            ui.syncingGridUi = true
            val hCnt = g.hGuides.size
            val vCnt = g.vGuides.size
            btnAxisSubH.isEnabled = hCnt > 0
            btnAxisSubH.alpha = if (hCnt > 0) 1f else 0.45f
            btnAxisClearH.isEnabled = hCnt > 0
            btnAxisClearH.alpha = if (hCnt > 0) 1f else 0.45f
            btnAxisSubV.isEnabled = vCnt > 0
            btnAxisSubV.alpha = if (vCnt > 0) 1f else 0.45f
            btnAxisClearV.isEnabled = vCnt > 0
            btnAxisClearV.alpha = if (vCnt > 0) 1f else 0.45f
            setHCountUi(hCnt)
            setVCountUi(vCnt)
            val (nh, ni) = GridGuideMath.normalizeActiveGuide(g, guideSelHoriz, guideSelIdx)
            guideSelHoriz = nh
            guideSelIdx = ni
            val totalG = hCnt + vCnt
            btnPrevG.isEnabled = totalG > 1
            btnNextG.isEnabled = totalG > 1
            btnPrevG.alpha = if (totalG > 1) 1f else 0.4f
            btnNextG.alpha = if (totalG > 1) 1f else 0.4f
            val pct = GridGuideMath.activeGuidePositionPct(g, nh, ni)
            if (pct != null) {
                val axisName = if (nh) "H#${ni + 1}" else "V#${ni + 1}"
                tvPosLbl.text = "Pos ($axisName)"
                tvPosPct.text = "$pct%"
                sbPos.progress = pct - 1
                sbPos.isEnabled = true
                btnPosM.isEnabled = true
                btnPosP.isEnabled = true
                posSbRow.alpha = 1f
            } else {
                tvPosLbl.text = "Pos"
                tvPosPct.text = "No guide"
                sbPos.progress = 49
                sbPos.isEnabled = false
                btnPosM.isEnabled = false
                btnPosP.isEnabled = false
                posSbRow.alpha = 0.45f
            }
            ui.syncingGridUi = wasSync
        }
        syncGuidesCardUi(curGrid)
        normalContainer.addView(guidesCard)

        normalContainer.addView(makeSectionLabel("GRID APPEARANCE"))
        val tuneCard = makeSectionCard()

        val colorRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(10), dp(2), dp(10))
        }
        val colorTitleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tvColorTitle = TextView(context).apply {
            text = "Grid Color"
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
        }
        val tvColorDesc = TextView(context).apply {
            text = "Tap swatch to choose grid line tint"
            textSize = 11f
        }
        colorTitleCol.addView(tvColorTitle)
        colorTitleCol.addView(tvColorDesc)

        gridColorSwatch = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(26))
        }
        fun updateColorSwatch(color: Int, d: Boolean) {
            gridColorSwatch.background = GradientDrawable().apply {
                setColor(color)
                cornerRadius = dp(7).toFloat()
                setStroke(dp(1), ThemeManager.borderColor(d))
            }
        }
        colorRow.addView(colorTitleCol)
        colorRow.addView(gridColorSwatch)
        tuneCard.addView(colorRow)

        val colorDiv = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
        }
        tuneCard.addView(colorDiv)

        themeRefreshHooks.add { d ->
            tvColorTitle.setTextColor(ThemeManager.textPrimary(d))
            tvColorDesc.setTextColor(ThemeManager.textSecondary(d))
            colorDiv.setBackgroundColor(ThemeManager.dividerColor(d))
            updateColorSwatch(callbacks.getProject().grid.color, d)
        }

        colorRow.setOnClickListener {
            val prevGrid = callbacks.getProject().grid
            ColorAndGradientDialogs.showColorPickerDialog(
                context = context,
                initialColor = prevGrid.color,
                project = callbacks.getProject(),
                allowImportExport = false,
                onLiveChange = { liveCol ->
                    updateColorSwatch(liveCol, ui.isDark())
                    callbacks.onUpdateGrid(callbacks.getProject().grid.copy(color = liveCol), false)
                },
                onCancel = {
                    updateColorSwatch(prevGrid.color, ui.isDark())
                    callbacks.onUpdateGrid(prevGrid, false)
                },
                isNested = true,
                nestedMatchHeight = ThemeManager.standardPopupDialogHeight(context)
            ) { picked ->
                updateColorSwatch(picked, ui.isDark())
                AppSettingsStore.update(context) { it.copy(defaultGridColor = picked) }
                callbacks.onUpdateGrid(callbacks.getProject().grid.copy(color = picked), false)
            }
        }

        fun addCardIntSlider(
            card: LinearLayout,
            label: String,
            minVal: Int,
            maxVal: Int,
            initialVal: Int,
            stepSize: Int = 1,
            suffix: String,
            hasDivider: Boolean,
            onChanged: (Int) -> Unit
        ): (Int) -> Unit {
            val box = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(2), dp(8), dp(2), dp(8))
            }
            val top = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val tvLbl = TextView(context).apply {
                text = label
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvVal = TextView(context).apply {
                text = "${initialVal.coerceIn(minVal, maxVal)}$suffix"
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
            }
            top.addView(tvLbl)
            top.addView(tvVal)
            box.addView(top)

            val sbRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4) }
            }
            val safeStep = stepSize.coerceAtLeast(1)
            val stepsCount = ((maxVal - minVal) / safeStep).coerceAtLeast(1)
            val sb = SeekBar(context).apply {
                max = stepsCount
                progress = ((initialVal.coerceIn(minVal, maxVal) - minVal) / safeStep).coerceIn(0, stepsCount)
                minimumHeight = 0
                layoutParams = LinearLayout.LayoutParams(0, dp(28), 1f)
            }
            sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = (minVal + p * safeStep).coerceIn(minVal, maxVal)
                    tvVal.text = "$v$suffix"
                    if (fromUser && !ui.syncingGridUi) onChanged(v)
                }
                override fun onStartTrackingTouch(s: SeekBar?) = Unit
                override fun onStopTrackingTouch(s: SeekBar?) = Unit
            })
            fun stepBy(delta: Int) {
                val next = (minVal + sb.progress * safeStep + delta * safeStep).coerceIn(minVal, maxVal)
                sb.progress = ((next - minVal) / safeStep).coerceIn(0, stepsCount)
                tvVal.text = "$next$suffix"
                if (!ui.syncingGridUi) onChanged(next)
            }
            val btnMinus = ImageButton(context).apply {
                layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
                setImageResource(R.drawable.ic_minus)
                setPadding(dp(6), dp(6), dp(6), dp(6))
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setOnClickListener { stepBy(-1) }
            }
            val btnPlus = ImageButton(context).apply {
                layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
                setImageResource(R.drawable.ic_plus_simple)
                setPadding(dp(6), dp(6), dp(6), dp(6))
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setOnClickListener { stepBy(1) }
            }
            sbRow.addView(btnMinus)
            sbRow.addView(sb)
            sbRow.addView(btnPlus)
            box.addView(sbRow)
            card.addView(box)

            val div = if (hasDivider) {
                View(context).apply {
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
                }.also { card.addView(it) }
            } else null

            themeRefreshHooks.add { d ->
                tvLbl.setTextColor(ThemeManager.textPrimary(d))
                tvVal.setTextColor(ThemeManager.textPrimary(d))
                ThemeManager.applySeekBarTheme(sb, d)
                btnMinus.background = ThemeManager.circleButtonDrawable(context, d)
                ThemeManager.styleOutlineCircleView(btnMinus)
                btnMinus.setColorFilter(ThemeManager.textPrimary(d))
                btnPlus.background = ThemeManager.circleButtonDrawable(context, d)
                ThemeManager.styleOutlineCircleView(btnPlus)
                btnPlus.setColorFilter(ThemeManager.textPrimary(d))
                div?.setBackgroundColor(ThemeManager.dividerColor(d))
            }

            return { newVal: Int ->
                val clamped = newVal.coerceIn(minVal, maxVal)
                sb.progress = ((clamped - minVal) / safeStep).coerceIn(0, stepsCount)
                tvVal.text = "$clamped$suffix"
            }
        }

        setGridSizeSlider = addCardIntSlider(tuneCard, "Grid Size", 8, 400, curGrid.size, 1, " px", true) { v ->
            AppSettingsStore.update(context) { it.copy(defaultGridSize = v) }
            callbacks.onUpdateGrid(callbacks.getProject().grid.copy(size = v), false)
        }
        setGridOpacitySlider = addCardIntSlider(tuneCard, "Grid Opacity", 5, 100, curGrid.opacity, 1, "%", false) { v ->
            AppSettingsStore.update(context) { it.copy(defaultGridOpacity = v) }
            callbacks.onUpdateGrid(callbacks.getProject().grid.copy(opacity = v), false)
        }
        normalContainer.addView(tuneCard)

        val quickRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val btnSetup = makeActionButton("Grid Setup", false, 0) {
            // handled via tag in SettingsDialogController
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        btnSetup.tag = "open_grid_setup"
        val btnFit = makeActionButton("Fit Canvas Zoom", false, 0) {
            callbacks.onFitCanvasZoom()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        quickRow.addView(btnSetup)
        quickRow.addView(btnFit)
        normalContainer.addView(quickRow)

        val btnResetNormal = makeActionButton("Reset to default", false, 0) {
            DialogUiHelpers.showConfirmDialog(
                context = context,
                title = "Confirmation :",
                message = "Are you sure you want to reset Normal Grid settings to default?",
                isNested = true
            ) {
                val defG = GridState()
                val defS = AppSettingsData()
                val updatedS = AppSettingsStore.update(context) {
                    it.copy(
                        defaultGridSize = defS.defaultGridSize,
                        defaultGridOpacity = defS.defaultGridOpacity,
                        defaultGridColor = defS.defaultGridColor
                    )
                }
                val nextG = callbacks.getProject().grid.copy(
                    showGuides = defG.showGuides,
                    size = defG.size,
                    opacity = defG.opacity,
                    color = defG.color,
                    hGuides = defG.hGuides,
                    vGuides = defG.vGuides
                )
                callbacks.onSettingsChanged(updatedS)
                callbacks.onUpdateGrid(nextG, true)
                Toast.makeText(context, "Restored default Normal Grid settings", Toast.LENGTH_SHORT).show()
            }
        }.apply {
            (layoutParams as? LinearLayout.LayoutParams)?.topMargin = dp(8)
        }
        normalContainer.addView(btnResetNormal)

        // =========================================================================
        // SUB-SECTION 2: ADVANCE GRID (Full port of TZ Photo Edit.html Grid Engine)
        // =========================================================================
        fun applyAdvGrid(enableEngine: Boolean? = null, gridEnabled: Boolean? = null, transform: (AdvancedGridConfig) -> AdvancedGridConfig) {
            val curProjGrid = callbacks.getProject().grid
            val nextAdv = transform(curProjGrid.advancedGrid).normalized()
            val nextGrid = curProjGrid.copy(
                enabled = gridEnabled ?: curProjGrid.enabled,
                advancedGrid = nextAdv
            )
            val updatedSettings = AppSettingsStore.update(context) {
                it.copy(
                    advancedGridTool = enableEngine ?: it.advancedGridTool,
                    defaultAdvancedGrid = nextAdv
                )
            }
            callbacks.onSettingsChanged(updatedSettings)
            callbacks.onUpdateGrid(nextGrid, false)
            syncAdvanceGridUi(updatedSettings, nextGrid)
        }

        // Helper for segmented button row
        fun <T> makeSegmentedRow(
            items: List<Pair<String, T>>,
            onSelect: (T) -> Unit
        ): Pair<LinearLayout, (T) -> Unit> {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4); bottomMargin = dp(6) }
            }
            val btns = ArrayList<Pair<T, TextView>>(items.size)
            var currentVal: T? = null
            fun paintBtns(d: Boolean) {
                for ((v, tv) in btns) {
                    val active = v == currentVal
                    tv.background = ThemeManager.pillDrawable(context, d, active = active, radiusDp = 8)
                    tv.setTextColor(if (active) ThemeManager.textPrimary(d) else ThemeManager.textSecondary(d))
                }
            }
            for ((idx, pair) in items.withIndex()) {
                val (lbl, value) = pair
                val tv = TextView(context).apply {
                    text = lbl
                    textSize = 11f
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    isSingleLine = true
                    setPadding(dp(4), dp(8), dp(4), dp(8))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx < items.lastIndex) marginEnd = dp(4)
                    }
                    setOnClickListener {
                        if (!ui.syncingGridUi) onSelect(value)
                    }
                }
                row.addView(tv)
                btns.add(value to tv)
            }
            themeRefreshHooks.add { d -> paintBtns(d) }
            return row to { v: T ->
                currentVal = v
                paintBtns(ui.isDark())
            }
        }

        fun makeSubLabel(textStr: String): TextView {
            return TextView(context).apply {
                text = textStr
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(2), dp(6), dp(2), dp(2))
            }.also { tv ->
                themeRefreshHooks.add { d -> tv.setTextColor(ThemeManager.textSecondary(d)) }
            }
        }

        val advanceToggleCard = makeSectionCard()
        swEnableAdvEngine = addSwitchRow(
            advanceToggleCard,
            "Advance Grid",
            "Enable 9-mode Advance Grid",
            curAppSettings.advancedGridTool,
            false
        ) { checked ->
            if (!ui.syncingGridUi) {
                // Always keep one grid mode active: turning Advance OFF auto-enables Normal Grid
                val enableAdv = checked
                val updated = AppSettingsStore.update(context) { it.copy(advancedGridTool = enableAdv) }
                val nextG = callbacks.getProject().grid.copy(enabled = true)
                callbacks.onSettingsChanged(updated)
                callbacks.onUpdateGrid(nextG, false)
                ui.syncingGridUi = true
                if (swGridOverlay.isChecked != !updated.advancedGridTool) {
                    swGridOverlay.setCheckedAnimatedSilently(!updated.advancedGridTool)
                }
                ui.syncingGridUi = false
                syncAdvanceGridUi(updated, nextG)
            }
        }
        advanceContainer.addView(advanceToggleCard)

        // Card 1: Grid Engine
        advanceContainer.addView(makeSectionLabel("GRID ENGINE"))
        val engineCard = makeSectionCard()

        val engineHeaderRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(8), dp(2), dp(6))
        }
        val tvAdvInfoPill = TextView(context).apply {
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(4), dp(10), dp(4))
            isSingleLine = true
        }
        val headerSpacer = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }
        engineHeaderRow.addView(tvAdvInfoPill)
        engineHeaderRow.addView(headerSpacer)
        engineCard.addView(engineHeaderRow)
        themeRefreshHooks.add { d ->
            tvAdvInfoPill.background = ThemeManager.pillDrawable(context, d, active = true, radiusDp = 20)
            tvAdvInfoPill.setTextColor(ThemeManager.textPrimary(d))
        }
        val swAdvShowGrid = addSwitchRow(
            engineCard,
            "Show Grid",
            "Display active grid overlay on artboard",
            curGrid.enabled,
            true
        ) { checked ->
            if (!ui.syncingGridUi) {
                callbacks.onUpdateGrid(callbacks.getProject().grid.copy(enabled = checked), false)
            }
        }
        val swAdvRulers = addSwitchRow(
            engineCard,
            "Pixel Rulers",
            "Show top and left coordinate rulers",
            curGrid.advancedGrid.rulers,
            true
        ) { checked ->
            if (!ui.syncingGridUi) {
                applyAdvGrid { it.copy(rulers = checked) }
            }
        }

        // 3x3 Mode Grid
        val modeItems = listOf(
            Triple("▦", "Symmetrical", AdvancedGridConfig.MODE_DIVISIONS),
            Triple("⊞", "Pixel Size", AdvancedGridConfig.MODE_SIZE),
            Triple("△", "Isometric", AdvancedGridConfig.MODE_ISOMETRIC),
            Triple("φ", "Golden φ", AdvancedGridConfig.MODE_GOLDEN),
            Triple("◎", "Radial Polar", AdvancedGridConfig.MODE_RADIAL),
            Triple("⬡", "Hexagonal", AdvancedGridConfig.MODE_HEX),
            Triple("ƒ", "Fibonacci", AdvancedGridConfig.MODE_FIBONACCI),
            Triple("⌖", "Perspective", AdvancedGridConfig.MODE_PERSPECTIVE),
            Triple("⌸", "Swiss", AdvancedGridConfig.MODE_SWISS)
        )
        val modeGridWrap = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(6))
        }
        val modeBtns = ArrayList<Triple<String, LinearLayout, Pair<TextView, TextView>>>(9)
        var currentAdvMode = curGrid.advancedGrid.mode
        fun paintModeButtons(d: Boolean) {
            for ((mId, cell, tvs) in modeBtns) {
                val active = mId == currentAdvMode
                cell.background = ThemeManager.pillDrawable(context, d, active = active, radiusDp = 10)
                tvs.first.setTextColor(ThemeManager.textPrimary(d))
                tvs.second.setTextColor(if (active) ThemeManager.textPrimary(d) else ThemeManager.textSecondary(d))
            }
        }
        for (rowIdx in 0 until 3) {
            val r = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = if (rowIdx < 2) dp(6) else 0 }
            }
            for (colIdx in 0 until 3) {
                val (icTxt, lbl, mId) = modeItems[rowIdx * 3 + colIdx]
                val cell = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    setPadding(dp(4), dp(8), dp(4), dp(8))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (colIdx < 2) marginEnd = dp(6)
                    }
                    setOnClickListener {
                        if (!ui.syncingGridUi) {
                            applyAdvGrid(enableEngine = true, gridEnabled = true) { it.copy(mode = mId) }
                        }
                    }
                }
                val tvIc = TextView(context).apply {
                    text = icTxt
                    textSize = 15f
                    gravity = Gravity.CENTER
                }
                val tvLbl = TextView(context).apply {
                    text = lbl
                    textSize = 10.5f
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    isSingleLine = true
                    setPadding(0, dp(2), 0, 0)
                }
                cell.addView(tvIc)
                cell.addView(tvLbl)
                r.addView(cell)
                modeBtns.add(Triple(mId, cell, tvIc to tvLbl))
            }
            modeGridWrap.addView(r)
        }
        themeRefreshHooks.add { d -> paintModeButtons(d) }
        engineCard.addView(modeGridWrap)
        advanceContainer.addView(engineCard)

        // Card 2: Geometry & Density (dynamic per mode)
        advanceContainer.addView(makeSectionLabel("GEOMETRY & DENSITY"))
        val geoCard = makeSectionCard()

        // 2a. Divisions (Symmetrical)
        val divBox = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val presetBtns = ArrayList<Pair<Int, TextView>>()
        var curColsPreset = curGrid.advancedGrid.cols
        var curRowsPreset = curGrid.advancedGrid.rows
        fun paintPresets(d: Boolean) {
            for ((v, tv) in presetBtns) {
                val active = curColsPreset == v && curRowsPreset == v
                tv.background = ThemeManager.pillDrawable(context, d, active = active, radiusDp = 8)
                tv.setTextColor(if (active) ThemeManager.textPrimary(d) else ThemeManager.textSecondary(d))
            }
        }
        for (pRow in 0 until 2) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = if (pRow == 0) dp(6) else dp(4) }
            }
            for (pCol in 0 until 4) {
                val v = AdvancedGridConfig.DIVISION_PRESETS[pRow * 4 + pCol]
                val tv = TextView(context).apply {
                    text = "${v}×${v}"
                    textSize = 11f
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    setPadding(dp(4), dp(7), dp(4), dp(7))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (pCol < 3) marginEnd = dp(4)
                    }
                    setOnClickListener {
                        if (!ui.syncingGridUi) {
                            applyAdvGrid { it.copy(cols = v, rows = v) }
                        }
                    }
                }
                row.addView(tv)
                presetBtns.add(v to tv)
            }
            divBox.addView(row)
        }
        themeRefreshHooks.add { d -> paintPresets(d) }

        val swAdvLink = addSwitchRow(
            divBox,
            "Sync Columns & Rows",
            "Keep columns and rows locked together",
            curGrid.advancedGrid.linkColsRows,
            true
        ) { checked ->
            if (!ui.syncingGridUi) applyAdvGrid { it.copy(linkColsRows = checked) }
        }
        divBox.addView(makeSubLabel("Subdivisions (Minor Lines)"))
        val (subRow, setSubSeg) = makeSegmentedRow(
            listOf("Off" to 1, "2×" to 2, "4×" to 4)
        ) { sub -> applyAdvGrid { it.copy(subdiv = sub) } }
        divBox.addView(subRow)

        val setAdvCols = addCardIntSlider(divBox, "Columns", 2, 64, curGrid.advancedGrid.cols, 1, "", true) { v ->
            applyAdvGrid { cfg -> if (cfg.linkColsRows) cfg.copy(cols = v, rows = v) else cfg.copy(cols = v) }
        }
        val setAdvRows = addCardIntSlider(divBox, "Rows", 2, 64, curGrid.advancedGrid.rows, 1, "", false) { v ->
            applyAdvGrid { cfg -> if (cfg.linkColsRows) cfg.copy(cols = v, rows = v) else cfg.copy(rows = v) }
        }
        geoCard.addView(divBox)

        // 2b. Pixel Size
        val sizeBox = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        val setAdvSize = addCardIntSlider(sizeBox, "Cell Size", 8, 400, curGrid.advancedGrid.size, 1, " px", true) { v ->
            applyAdvGrid { it.copy(size = v) }
        }
        val setAdvMajor = addCardIntSlider(sizeBox, "Major Line Every", 2, 10, curGrid.advancedGrid.majorEvery, 1, "", false) { v ->
            applyAdvGrid { it.copy(majorEvery = v) }
        }
        geoCard.addView(sizeBox)

        // 2c. Isometric
        val isoBox = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        isoBox.addView(makeSubLabel("Projection Angle"))
        val (isoAngRow, setIsoAngSeg) = makeSegmentedRow(
            listOf("26.6° (2:1)" to 26.565f, "30° Iso" to 30f, "35° Steep" to 35f)
        ) { ang -> applyAdvGrid { it.copy(isoAngle = ang) } }
        isoBox.addView(isoAngRow)
        val setAdvIsoSize = addCardIntSlider(isoBox, "Isometric Spacing", 16, 240, curGrid.advancedGrid.isoSize, 1, " px", false) { v ->
            applyAdvGrid { it.copy(isoSize = v) }
        }
        geoCard.addView(isoBox)

        // 2d. Golden Ratio
        val goldenBox = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        val swAdvSpiral = addSwitchRow(
            goldenBox,
            "Golden Spiral Curve",
            "Overlay recursive Fibonacci arc spiral",
            curGrid.advancedGrid.spiral,
            true
        ) { checked ->
            if (!ui.syncingGridUi) applyAdvGrid { it.copy(spiral = checked) }
        }
        goldenBox.addView(makeSubLabel("Spiral Anchor Corner"))
        val (spiralRow, setSpiralCornerSeg) = makeSegmentedRow(
            listOf("TL" to 0, "TR" to 1, "BR" to 2, "BL" to 3)
        ) { sc -> applyAdvGrid { it.copy(spiralCorner = sc) } }
        goldenBox.addView(spiralRow)
        geoCard.addView(goldenBox)

        // 2e. Radial Polar
        val radialBox = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        val setAdvRings = addCardIntSlider(radialBox, "Concentric Rings", 2, 24, curGrid.advancedGrid.rings, 1, "", true) { v ->
            applyAdvGrid { it.copy(rings = v) }
        }
        val setAdvSpokes = addCardIntSlider(radialBox, "Radial Spokes", 4, 36, curGrid.advancedGrid.spokes, 2, "", false) { v ->
            applyAdvGrid { it.copy(spokes = v) }
        }
        geoCard.addView(radialBox)

        // 2f. Hexagonal
        val hexBox = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        hexBox.addView(makeSubLabel("Hex Orientation"))
        val (hexOriRow, setHexOriSeg) = makeSegmentedRow(
            listOf("Flat Top" to AdvancedGridConfig.HEX_FLAT, "Pointy Top" to AdvancedGridConfig.HEX_POINTY)
        ) { ori -> applyAdvGrid { it.copy(hexOri = ori) } }
        hexBox.addView(hexOriRow)
        val setAdvHexSize = addCardIntSlider(hexBox, "Hex Radius", 16, 200, curGrid.advancedGrid.hexSize, 1, " px", false) { v ->
            applyAdvGrid { it.copy(hexSize = v) }
        }
        geoCard.addView(hexBox)

        // 2g. Fibonacci
        val fibBox = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        val swAdvFibMirror = addSwitchRow(
            fibBox,
            "Mirror Both Axes",
            "Symmetrically mirror harmonic lines across center",
            curGrid.advancedGrid.fibMirror,
            true
        ) { checked ->
            if (!ui.syncingGridUi) applyAdvGrid { it.copy(fibMirror = checked) }
        }
        val setAdvFibSteps = addCardIntSlider(fibBox, "Harmonic Steps", 3, 9, curGrid.advancedGrid.fibSteps, 1, "", false) { v ->
            applyAdvGrid { it.copy(fibSteps = v) }
        }
        geoCard.addView(fibBox)

        // 2h. Perspective
        val perspBox = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        perspBox.addView(makeSubLabel("Vanishing Points"))
        val (vpRow, setPerspPtsSeg) = makeSegmentedRow(
            listOf("1-Point Center" to 1, "2-Point Horizon" to 2)
        ) { pts -> applyAdvGrid { it.copy(perspPts = pts) } }
        perspBox.addView(vpRow)
        val setAdvHorizon = addCardIntSlider(perspBox, "Horizon Height", 5, 95, curGrid.advancedGrid.horizon, 1, "%", true) { v ->
            applyAdvGrid { it.copy(horizon = v) }
        }
        val setAdvRays = addCardIntSlider(perspBox, "Ray Density", 6, 36, curGrid.advancedGrid.rays, 2, "", false) { v ->
            applyAdvGrid { it.copy(rays = v) }
        }
        geoCard.addView(perspBox)

        // 2i. Swiss Hairline
        val swissBox = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        val setAdvSwissV = addCardIntSlider(swissBox, "Vertical Divisions", 2, 16, curGrid.advancedGrid.swissV, 1, "", true) { v ->
            applyAdvGrid { it.copy(swissV = v) }
        }
        val setAdvSwissBase = addCardIntSlider(swissBox, "Baseline Rhythm", 16, 160, curGrid.advancedGrid.swissBase, 1, " px", false) { v ->
            applyAdvGrid { it.copy(swissBase = v) }
        }
        geoCard.addView(swissBox)
        advanceContainer.addView(geoCard)

        // Card 3: Style & Guides
        advanceContainer.addView(makeSectionLabel("STYLE & GUIDES"))
        val styleCard = makeSectionCard()

        val advColorRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(10), dp(2), dp(10))
        }
        val advColorCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tvAdvColorTitle = TextView(context).apply {
            text = "Grid Color"
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
        }
        val tvAdvColorHex = TextView(context).apply {
            textSize = 11f
        }
        advColorCol.addView(tvAdvColorTitle)
        advColorCol.addView(tvAdvColorHex)
        val advColorSwatch = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(26))
        }
        fun updateAdvColorSwatch(color: Int, d: Boolean) {
            advColorSwatch.background = GradientDrawable().apply {
                setColor(color)
                cornerRadius = dp(7).toFloat()
                setStroke(dp(1), ThemeManager.borderColor(d))
            }
            tvAdvColorHex.text = String.format("#%06X", 0xFFFFFF and color)
        }
        advColorRow.addView(advColorCol)
        advColorRow.addView(advColorSwatch)
        advColorRow.setOnClickListener {
            val prev = callbacks.getProject().grid.advancedGrid
            ColorAndGradientDialogs.showColorPickerDialog(
                context = context,
                initialColor = prev.color,
                project = callbacks.getProject(),
                allowImportExport = false,
                onLiveChange = { c ->
                    updateAdvColorSwatch(c, ui.isDark())
                    applyAdvGrid { it.copy(color = c) }
                },
                onCancel = {
                    updateAdvColorSwatch(prev.color, ui.isDark())
                    applyAdvGrid { prev }
                },
                isNested = true,
                nestedMatchHeight = ThemeManager.standardPopupDialogHeight(context)
            ) { picked ->
                updateAdvColorSwatch(picked, ui.isDark())
                applyAdvGrid { it.copy(color = picked) }
            }
        }
        styleCard.addView(advColorRow)
        themeRefreshHooks.add { d ->
            tvAdvColorTitle.setTextColor(ThemeManager.textPrimary(d))
            tvAdvColorHex.setTextColor(ThemeManager.textSecondary(d))
            updateAdvColorSwatch(callbacks.getProject().grid.advancedGrid.color, d)
        }

        styleCard.addView(makeSubLabel("Pattern Style"))
        val (styleSegRow, setStyleSeg) = makeSegmentedRow(
            listOf(
                "Lines" to AdvancedGridConfig.STYLE_LINES,
                "Dots" to AdvancedGridConfig.STYLE_DOTS,
                "Crosses" to AdvancedGridConfig.STYLE_CROSS,
                "Dashed" to AdvancedGridConfig.STYLE_DASHED
            )
        ) { st -> applyAdvGrid { it.copy(style = st) } }
        styleCard.addView(styleSegRow)

        styleCard.addView(makeSubLabel("Center Line Color"))
        val (centerColRow, setCenterColSeg) = makeSegmentedRow(
            listOf(
                "Match Grid" to AdvancedGridConfig.CENTER_COLOR_GRID,
                "Accent Color" to AdvancedGridConfig.CENTER_COLOR_ACCENT
            )
        ) { cc -> applyAdvGrid { it.copy(centerColor = cc) } }
        styleCard.addView(centerColRow)

        val swAdvCenterLines = addSwitchRow(styleCard, "Center Lines", "Crisp horizontal & vertical center crosshair", curGrid.advancedGrid.centerLines, true) { c ->
            if (!ui.syncingGridUi) applyAdvGrid { it.copy(centerLines = c) }
        }
        val swAdvDiagonals = addSwitchRow(styleCard, "Diagonals (X)", "Corner-to-corner composition diagonals", curGrid.advancedGrid.diagonals, true) { c ->
            if (!ui.syncingGridUi) applyAdvGrid { it.copy(diagonals = c) }
        }
        val swAdvBorder = addSwitchRow(styleCard, "Outer Border", "Highlight artboard outer frame", curGrid.advancedGrid.border, true) { c ->
            if (!ui.syncingGridUi) applyAdvGrid { it.copy(border = c) }
        }
        val swAdvSafeMargin = addSwitchRow(styleCard, "Safe Margin (5%)", "Dashed inner safe-area frame", curGrid.advancedGrid.safeMargin, true) { c ->
            if (!ui.syncingGridUi) applyAdvGrid { it.copy(safeMargin = c) }
        }

        val setAdvOpacity = addCardIntSlider(styleCard, "Opacity", 5, 100, curGrid.advancedGrid.opacity, 1, "%", true) { v ->
            applyAdvGrid { it.copy(opacity = v) }
        }

        // Line Weight slider (0.5 to 3.0 step 0.25 -> 0..10)
        val lwBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2), dp(8), dp(2), dp(8))
        }
        val lwTop = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tvLwLbl = TextView(context).apply {
            text = "Line Weight"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tvLwVal = TextView(context).apply {
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
        }
        lwTop.addView(tvLwLbl)
        lwTop.addView(tvLwVal)
        val sbLw = SeekBar(context).apply {
            max = 10
            minimumHeight = 0
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(28))
        }
        fun formatLw(w: Float): String {
            return if (abs(w - w.roundToInt()) < 0.01f) "${w.roundToInt()} px" else "$w px"
        }
        sbLw.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                val w = 0.5f + p * 0.25f
                tvLwVal.text = formatLw(w)
                if (fromUser && !ui.syncingGridUi) {
                    applyAdvGrid { it.copy(lineWidth = w) }
                }
            }
            override fun onStartTrackingTouch(s: SeekBar?) = Unit
            override fun onStopTrackingTouch(s: SeekBar?) = Unit
        })
        lwBox.addView(lwTop)
        lwBox.addView(sbLw)
        styleCard.addView(lwBox)
        themeRefreshHooks.add { d ->
            tvLwLbl.setTextColor(ThemeManager.textPrimary(d))
            tvLwVal.setTextColor(ThemeManager.textPrimary(d))
            ThemeManager.applySeekBarTheme(sbLw, d)
        }
        advanceContainer.addView(styleCard)

        val btnResetAdvance = makeActionButton("Reset to default", false, 0) {
            DialogUiHelpers.showConfirmDialog(
                context = context,
                title = "Confirmation :",
                message = "Are you sure you want to reset Advance Grid settings to default?",
                isNested = true
            ) {
                val defAdv = AdvancedGridConfig()
                applyAdvGrid(enableEngine = true, gridEnabled = true) { defAdv }
                Toast.makeText(context, "Restored default Advance Grid settings", Toast.LENGTH_SHORT).show()
            }
        }
        advanceContainer.addView(btnResetAdvance)

        val modeVisibilityMap = mapOf(
            AdvancedGridConfig.MODE_DIVISIONS to divBox,
            AdvancedGridConfig.MODE_SIZE to sizeBox,
            AdvancedGridConfig.MODE_ISOMETRIC to isoBox,
            AdvancedGridConfig.MODE_GOLDEN to goldenBox,
            AdvancedGridConfig.MODE_RADIAL to radialBox,
            AdvancedGridConfig.MODE_HEX to hexBox,
            AdvancedGridConfig.MODE_FIBONACCI to fibBox,
            AdvancedGridConfig.MODE_PERSPECTIVE to perspBox,
            AdvancedGridConfig.MODE_SWISS to swissBox
        )

        syncAdvanceGridUi = { s, g ->
            val wasSync = ui.syncingGridUi
            ui.syncingGridUi = true
            val cfg = g.advancedGrid.normalized()
            val ab = callbacks.getProject().activeArtboard()
            tvAdvInfoPill.text = AdvancedGridMath.formatInfoLabel(ab.width.toFloat(), ab.height.toFloat(), cfg)
            if (swEnableAdvEngine.isChecked != s.advancedGridTool) swEnableAdvEngine.setCheckedSilently(s.advancedGridTool)
            swAdvShowGrid.setCheckedSilently(g.enabled)
            swAdvRulers.setCheckedSilently(cfg.rulers)
            currentAdvMode = cfg.mode
            paintModeButtons(ui.isDark())
            modeVisibilityMap.forEach { (k, v) -> v.visibility = if (k == cfg.mode) View.VISIBLE else View.GONE }
            curColsPreset = cfg.cols
            curRowsPreset = cfg.rows
            paintPresets(ui.isDark())
            swAdvLink.setCheckedSilently(cfg.linkColsRows)
            setSubSeg(cfg.subdiv)
            setAdvCols(cfg.cols)
            setAdvRows(cfg.rows)
            setAdvSize(cfg.size)
            setAdvMajor(cfg.majorEvery)
            setIsoAngSeg(
                when {
                    abs(cfg.isoAngle - 26.565f) < 1.5f -> 26.565f
                    abs(cfg.isoAngle - 35f) < 1.5f -> 35f
                    else -> 30f
                }
            )
            setAdvIsoSize(cfg.isoSize)
            swAdvSpiral.setCheckedSilently(cfg.spiral)
            setSpiralCornerSeg(cfg.spiralCorner)
            setAdvRings(cfg.rings)
            setAdvSpokes(cfg.spokes)
            setHexOriSeg(cfg.hexOri)
            setAdvHexSize(cfg.hexSize)
            swAdvFibMirror.setCheckedSilently(cfg.fibMirror)
            setAdvFibSteps(cfg.fibSteps)
            setPerspPtsSeg(cfg.perspPts)
            setAdvHorizon(cfg.horizon)
            setAdvRays(cfg.rays)
            setAdvSwissV(cfg.swissV)
            setAdvSwissBase(cfg.swissBase)
            updateAdvColorSwatch(cfg.color, ui.isDark())
            setStyleSeg(cfg.style)
            setCenterColSeg(cfg.centerColor)
            swAdvCenterLines.setCheckedSilently(cfg.centerLines)
            swAdvDiagonals.setCheckedSilently(cfg.diagonals)
            swAdvBorder.setCheckedSilently(cfg.border)
            swAdvSafeMargin.setCheckedSilently(cfg.safeMargin)
            setAdvOpacity(cfg.opacity)
            sbLw.progress = ((cfg.lineWidth - 0.5f) / 0.25f).roundToInt().coerceIn(0, 10)
            tvLwVal.text = formatLw(cfg.lineWidth)
            ui.syncingGridUi = wasSync
        }

        root.addView(normalContainer)
        root.addView(advanceContainer)

        refreshSubSectionSwitcher(ui.isDark())
        syncAdvanceGridUi(curAppSettings, curGrid)
    }

    val syncFromState: (AppSettingsData, GridState) -> Unit = { s, g ->
        syncGuidesCardUi(g)
        if (swGridOverlay.isChecked != !s.advancedGridTool) swGridOverlay.setCheckedSilently(!s.advancedGridTool)
        swCustomGuides.setCheckedSilently(g.showGuides)
        setGridSizeSlider(g.size)
        setGridOpacitySlider(g.opacity)
        syncAdvanceGridUi(s, g)
    }
    return pageGrid to syncFromState
}
