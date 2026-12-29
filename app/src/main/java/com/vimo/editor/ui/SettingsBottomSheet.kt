package com.vimo.editor.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.TooltipCompat
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.vimo.editor.AppPrefs
import com.vimo.editor.R
import kotlin.math.roundToInt

object SettingsBottomSheet {

    fun show(
        context: Context,
        prefs: AppPrefs,
        hasAllFilesAccess: Boolean,
        onSettingsChanged: () -> Unit,
        onThemeSelected: (theme: VimoTheme, darkModeChanged: Boolean) -> Unit,
        onAddLocalWorkspace: () -> Unit,
        onOpenCloudSync: () -> Unit,
        onManageWorkspaces: () -> Unit,
        onOpenStoragePermission: () -> Unit
    ) {
        val dialog = BottomSheetDialog(context)
        val view = LayoutInflater.from(context).inflate(R.layout.sheet_settings, null)
        dialog.setContentView(view)

        dialog.window?.setDimAmount(0.18f)
        dialog.setOnShowListener {
            val bottomSheet = dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            bottomSheet?.setBackgroundColor(Color.TRANSPARENT)
            if (bottomSheet != null) {
                val behavior = BottomSheetBehavior.from(bottomSheet)
                behavior.peekHeight = (context.resources.displayMetrics.heightPixels * 0.58f).toInt()
                behavior.state = BottomSheetBehavior.STATE_COLLAPSED
                behavior.skipCollapsed = false
            }
        }

        val sheetRoot = view.findViewById<View>(R.id.sheet_root)
        val tvTitle = view.findViewById<TextView>(R.id.tv_sheet_title)
        val btnDone = view.findViewById<TextView>(R.id.btn_sheet_done)
        val secHeaders = listOf<TextView>(
            view.findViewById(R.id.tv_sec_appearance),
            view.findViewById(R.id.tv_sec_editor),
            view.findViewById(R.id.tv_sec_sync),
            view.findViewById(R.id.tv_sec_storage)
        )

        val tvFontLabel = view.findViewById<TextView>(R.id.tv_font_label)
        val tvFontValue = view.findViewById<TextView>(R.id.tv_font_value)
        val btnFontDec = view.findViewById<TextView>(R.id.btn_font_dec)
        val btnFontInc = view.findViewById<TextView>(R.id.btn_font_inc)
        val sliderFont = view.findViewById<Slider>(R.id.slider_font_size)

        val tvThemeLabel = view.findViewById<TextView>(R.id.tv_theme_label)
        val swatchesContainer = view.findViewById<LinearLayout>(R.id.theme_swatches_container)

        val swRnu = view.findViewById<MaterialSwitch>(R.id.sw_relative_numbers)
        val swWrap = view.findViewById<MaterialSwitch>(R.id.sw_word_wrap)
        val swExpandTab = view.findViewById<MaterialSwitch>(R.id.sw_expand_tab)

        val tvTabLabel = view.findViewById<TextView>(R.id.tv_tab_label)
        val btnTab2 = view.findViewById<TextView>(R.id.btn_tab_2)
        val btnTab4 = view.findViewById<TextView>(R.id.btn_tab_4)
        val btnTab8 = view.findViewById<TextView>(R.id.btn_tab_8)

        val tvJkLabel = view.findViewById<TextView>(R.id.tv_jk_label)
        val tvJkValue = view.findViewById<TextView>(R.id.tv_jk_value)
        val sliderJk = view.findViewById<Slider>(R.id.slider_jk_timeout)

        val swSkipBinary = view.findViewById<MaterialSwitch>(R.id.sw_skip_binary)
        val tvMaxSizeLabel = view.findViewById<TextView>(R.id.tv_max_size_label)
        val btnSize1 = view.findViewById<TextView>(R.id.btn_size_1)
        val btnSize5 = view.findViewById<TextView>(R.id.btn_size_5)
        val btnSize10 = view.findViewById<TextView>(R.id.btn_size_10)
        val btnSizeAll = view.findViewById<TextView>(R.id.btn_size_all)

        val btnAddLocal = view.findViewById<TextView>(R.id.btn_sheet_add_local)
        val btnSync = view.findViewById<TextView>(R.id.btn_sheet_sync)
        val btnManageWs = view.findViewById<TextView>(R.id.btn_sheet_manage_workspaces)
        val btnStorage = view.findViewById<TextView>(R.id.btn_sheet_storage_perm)

        val dp = context.resources.displayMetrics.density

        fun pillDrawable(bg: Int, strokeColor: Int? = null, strokeWidthDp: Float = 0f): GradientDrawable =
            GradientDrawable().apply {
                setColor(bg)
                cornerRadius = 6f * dp
                if (strokeColor != null && strokeWidthDp > 0f) {
                    setStroke((strokeWidthDp * dp).toInt(), strokeColor)
                }
            }

        fun styleSelectablePill(tv: TextView, selected: Boolean, theme: VimoTheme) {
            tv.background = pillDrawable(if (selected) theme.accent else theme.surfaceElevated)
            tv.setTextColor(if (selected) theme.onAccent else theme.text)
        }

        fun applySheetTheme(theme: VimoTheme) {
            val r = 18f * dp
            sheetRoot.background = GradientDrawable().apply {
                setColor(theme.surface)
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            listOf(tvTitle, tvFontLabel, tvFontValue, tvThemeLabel, tvTabLabel, tvJkLabel, tvMaxSizeLabel).forEach {
                it.setTextColor(theme.text)
            }
            tvJkValue.setTextColor(theme.textMuted)
            secHeaders.forEach { it.setTextColor(theme.accent) }

            val trackState = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(theme.accent, theme.surfaceElevated)
            )
            val thumbState = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(theme.onAccent, theme.textMuted)
            )
            listOf(swRnu, swWrap, swExpandTab, swSkipBinary).forEach { sw ->
                sw.setTextColor(theme.text)
                sw.trackTintList = trackState
                sw.thumbTintList = thumbState
            }

            listOf(sliderFont, sliderJk).forEach { sl ->
                sl.thumbTintList = ColorStateList.valueOf(theme.accent)
                sl.trackActiveTintList = ColorStateList.valueOf(theme.accent)
                sl.trackInactiveTintList = ColorStateList.valueOf(theme.surfaceElevated)
            }

            btnDone.background = pillDrawable(theme.surfaceElevated)
            btnDone.setTextColor(theme.accent)
            listOf(btnFontDec, btnFontInc, btnAddLocal).forEach {
                it.background = pillDrawable(theme.surfaceElevated)
                it.setTextColor(theme.text)
            }
            btnSync.background = pillDrawable(theme.surfaceElevated)
            btnSync.setTextColor(theme.accent)
            btnManageWs.background = pillDrawable(theme.surfaceElevated)
            btnManageWs.setTextColor(theme.red)
            btnStorage.background = pillDrawable(theme.surfaceElevated)
            if (hasAllFilesAccess) {
                btnStorage.text = "/sdcard All Files Access: Granted ✓"
                btnStorage.setTextColor(theme.green)
            } else {
                btnStorage.text = "Grant /sdcard All Files Access"
                btnStorage.setTextColor(theme.yellow)
            }

            // Tab & size pills
            val tw = prefs.tabWidth
            styleSelectablePill(btnTab2, tw == 2, theme)
            styleSelectablePill(btnTab4, tw == 4, theme)
            styleSelectablePill(btnTab8, tw == 8, theme)

            val mb = prefs.syncMaxFileSizeMb
            styleSelectablePill(btnSize1, mb == 1, theme)
            styleSelectablePill(btnSize5, mb == 5, theme)
            styleSelectablePill(btnSize10, mb == 10, theme)
            styleSelectablePill(btnSizeAll, mb == 0, theme)
        }

        fun rebuildThemeSwatches() {
            val activeTheme = VimoThemes.byId(prefs.themeId)
            swatchesContainer.removeAllViews()
            for (t in VimoThemes.all) {
                val isSelected = t.id == activeTheme.id
                val card = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    val padH = (10 * dp).toInt()
                    val padV = (8 * dp).toInt()
                    setPadding(padH, padV, padH, padV)
                    background = pillDrawable(
                        bg = t.bg,
                        strokeColor = if (isSelected) t.accent else t.border,
                        strokeWidthDp = if (isSelected) 2.2f else 1f
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        marginEnd = (8 * dp).toInt()
                    }
                }

                // Mini 3-dot syntax color preview bar
                val dotsRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                }
                for (dotColor in listOf(t.accent, t.mauve, t.green, t.peach)) {
                    val dot = View(context).apply {
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(dotColor)
                        }
                        layoutParams = LinearLayout.LayoutParams((7 * dp).toInt(), (7 * dp).toInt()).apply {
                            marginEnd = (4 * dp).toInt()
                        }
                    }
                    dotsRow.addView(dot)
                }

                val nameTv = TextView(context).apply {
                    text = t.displayName
                    textSize = 11.5f
                    setTextColor(t.text)
                    setTypeface(null, if (isSelected) Typeface.BOLD else Typeface.NORMAL)
                    setPadding(0, (5 * dp).toInt(), 0, 0)
                    isSingleLine = true
                }

                card.addView(dotsRow)
                card.addView(nameTv)
                card.setOnClickListener {
                    val prev = VimoThemes.byId(prefs.themeId)
                    if (prev.id == t.id) return@setOnClickListener
                    val darkModeChanged = prev.isDark != t.isDark
                    prefs.themeId = t.id
                    if (darkModeChanged) {
                        dialog.dismiss()
                        onThemeSelected(t, true)
                    } else {
                        applySheetTheme(t)
                        rebuildThemeSwatches()
                        onThemeSelected(t, false)
                    }
                }
                swatchesContainer.addView(card)
            }
        }

        fun updateFontUi(sizeSp: Float) {
            val clamped = sizeSp.roundToInt().coerceIn(10, 28)
            tvFontValue.text = "$clamped sp"
            if (sliderFont.value.roundToInt() != clamped) {
                sliderFont.value = clamped.toFloat()
            }
        }

        fun updateJkUi(ms: Long) {
            tvJkValue.text = if (ms <= 0L) "Off" else "$ms ms"
            val snapped = ((ms / 50L) * 50L).coerceIn(0L, 500L).toFloat()
            if (sliderJk.value != snapped) sliderJk.value = snapped
        }

        // Initial values & tooltips
        TooltipCompat.setTooltipText(btnFontDec, "Decrease font size")
        TooltipCompat.setTooltipText(btnFontInc, "Increase font size")
        TooltipCompat.setTooltipText(btnTab2, "2 spaces per tab")
        TooltipCompat.setTooltipText(btnTab4, "4 spaces per tab")
        TooltipCompat.setTooltipText(btnTab8, "8 spaces per tab")
        TooltipCompat.setTooltipText(btnSize1, "Skip cloud files larger than 1 MB")
        TooltipCompat.setTooltipText(btnSize5, "Skip cloud files larger than 5 MB")
        TooltipCompat.setTooltipText(btnSize10, "Skip cloud files larger than 10 MB")
        TooltipCompat.setTooltipText(btnSizeAll, "Sync files of any size")
        TooltipCompat.setTooltipText(btnAddLocal, "Add an existing /sdcard folder as a workspace")
        TooltipCompat.setTooltipText(btnSync, "Configure Dropbox OAuth & link cloud folders")
        TooltipCompat.setTooltipText(btnManageWs, "Unlink workspaces or clean up local mirrors")

        updateFontUi(prefs.fontSizeSp)
        swRnu.isChecked = prefs.relativeLineNumbers
        swWrap.isChecked = prefs.wordWrap
        swExpandTab.isChecked = prefs.expandTab
        updateJkUi(prefs.jkTimeoutMs)
        swSkipBinary.isChecked = prefs.syncSkipBinaryFiles

        applySheetTheme(VimoThemes.byId(prefs.themeId))
        rebuildThemeSwatches()

        // Listeners
        btnDone.setOnClickListener { dialog.dismiss() }

        sliderFont.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                prefs.fontSizeSp = value
                updateFontUi(value)
                onSettingsChanged()
            }
        }
        btnFontDec.setOnClickListener {
            val next = (prefs.fontSizeSp - 1f).coerceAtLeast(10f)
            prefs.fontSizeSp = next
            updateFontUi(next)
            onSettingsChanged()
        }
        btnFontInc.setOnClickListener {
            val next = (prefs.fontSizeSp + 1f).coerceAtMost(28f)
            prefs.fontSizeSp = next
            updateFontUi(next)
            onSettingsChanged()
        }

        swRnu.setOnCheckedChangeListener { _, checked ->
            prefs.relativeLineNumbers = checked
            onSettingsChanged()
        }
        swWrap.setOnCheckedChangeListener { _, checked ->
            prefs.wordWrap = checked
            onSettingsChanged()
        }
        swExpandTab.setOnCheckedChangeListener { _, checked ->
            prefs.expandTab = checked
            onSettingsChanged()
        }

        btnTab2.setOnClickListener { prefs.tabWidth = 2; applySheetTheme(VimoThemes.byId(prefs.themeId)); onSettingsChanged() }
        btnTab4.setOnClickListener { prefs.tabWidth = 4; applySheetTheme(VimoThemes.byId(prefs.themeId)); onSettingsChanged() }
        btnTab8.setOnClickListener { prefs.tabWidth = 8; applySheetTheme(VimoThemes.byId(prefs.themeId)); onSettingsChanged() }

        sliderJk.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                val ms = value.roundToInt().toLong()
                prefs.jkTimeoutMs = ms
                updateJkUi(ms)
                onSettingsChanged()
            }
        }

        swSkipBinary.setOnCheckedChangeListener { _, checked ->
            prefs.syncSkipBinaryFiles = checked
        }
        btnSize1.setOnClickListener { prefs.syncMaxFileSizeMb = 1; applySheetTheme(VimoThemes.byId(prefs.themeId)) }
        btnSize5.setOnClickListener { prefs.syncMaxFileSizeMb = 5; applySheetTheme(VimoThemes.byId(prefs.themeId)) }
        btnSize10.setOnClickListener { prefs.syncMaxFileSizeMb = 10; applySheetTheme(VimoThemes.byId(prefs.themeId)) }
        btnSizeAll.setOnClickListener { prefs.syncMaxFileSizeMb = 0; applySheetTheme(VimoThemes.byId(prefs.themeId)) }

        btnAddLocal.setOnClickListener { dialog.dismiss(); onAddLocalWorkspace() }
        btnSync.setOnClickListener { dialog.dismiss(); onOpenCloudSync() }
        btnManageWs.setOnClickListener { dialog.dismiss(); onManageWorkspaces() }
        btnStorage.setOnClickListener { dialog.dismiss(); onOpenStoragePermission() }

        dialog.show()
    }
}
