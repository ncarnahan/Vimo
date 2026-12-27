package com.vimo.editor.ui

import android.content.Context
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.widget.TextView
import androidx.core.content.ContextCompat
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
        onThemeChanged: (isDark: Boolean) -> Unit,
        onAddLocalWorkspace: () -> Unit,
        onOpenCloudSync: () -> Unit,
        onManageWorkspaces: () -> Unit,
        onOpenStoragePermission: () -> Unit
    ) {
        val dialog = BottomSheetDialog(context)
        val view = LayoutInflater.from(context).inflate(R.layout.sheet_settings, null)
        dialog.setContentView(view)

        // Light scrim so the current document remains clearly visible above the sheet
        dialog.window?.setDimAmount(0.18f)
        dialog.setOnShowListener {
            val bottomSheet = dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            bottomSheet?.setBackgroundColor(Color.TRANSPARENT)
            if (bottomSheet != null) {
                val behavior = BottomSheetBehavior.from(bottomSheet)
                behavior.peekHeight = (context.resources.displayMetrics.heightPixels * 0.56f).toInt()
                behavior.state = BottomSheetBehavior.STATE_COLLAPSED
                behavior.skipCollapsed = false
            }
        }

        val btnDone = view.findViewById<TextView>(R.id.btn_sheet_done)

        val tvFontValue = view.findViewById<TextView>(R.id.tv_font_value)
        val btnFontDec = view.findViewById<TextView>(R.id.btn_font_dec)
        val btnFontInc = view.findViewById<TextView>(R.id.btn_font_inc)
        val sliderFont = view.findViewById<Slider>(R.id.slider_font_size)

        val btnThemeDark = view.findViewById<TextView>(R.id.btn_theme_dark)
        val btnThemeLight = view.findViewById<TextView>(R.id.btn_theme_light)

        val swRnu = view.findViewById<MaterialSwitch>(R.id.sw_relative_numbers)
        val swWrap = view.findViewById<MaterialSwitch>(R.id.sw_word_wrap)
        val swExpandTab = view.findViewById<MaterialSwitch>(R.id.sw_expand_tab)

        val btnTab2 = view.findViewById<TextView>(R.id.btn_tab_2)
        val btnTab4 = view.findViewById<TextView>(R.id.btn_tab_4)
        val btnTab8 = view.findViewById<TextView>(R.id.btn_tab_8)

        val tvJkValue = view.findViewById<TextView>(R.id.tv_jk_value)
        val sliderJk = view.findViewById<Slider>(R.id.slider_jk_timeout)

        val swSkipBinary = view.findViewById<MaterialSwitch>(R.id.sw_skip_binary)
        val btnSize1 = view.findViewById<TextView>(R.id.btn_size_1)
        val btnSize5 = view.findViewById<TextView>(R.id.btn_size_5)
        val btnSize10 = view.findViewById<TextView>(R.id.btn_size_10)
        val btnSizeAll = view.findViewById<TextView>(R.id.btn_size_all)

        val btnAddLocal = view.findViewById<TextView>(R.id.btn_sheet_add_local)
        val btnSync = view.findViewById<TextView>(R.id.btn_sheet_sync)
        val btnManageWs = view.findViewById<TextView>(R.id.btn_sheet_manage_workspaces)
        val btnStorage = view.findViewById<TextView>(R.id.btn_sheet_storage_perm)

        fun updateFontUi(sizeSp: Float) {
            val clamped = sizeSp.roundToInt().coerceIn(10, 28)
            tvFontValue.text = "$clamped sp"
            if (sliderFont.value.roundToInt() != clamped) {
                sliderFont.value = clamped.toFloat()
            }
        }

        fun updateThemeButtons() {
            btnThemeDark.isSelected = prefs.isDarkTheme
            btnThemeLight.isSelected = !prefs.isDarkTheme
        }

        fun updateTabButtons() {
            val w = prefs.tabWidth
            btnTab2.isSelected = (w == 2)
            btnTab4.isSelected = (w == 4)
            btnTab8.isSelected = (w == 8)
        }

        fun updateJkUi(ms: Long) {
            tvJkValue.text = if (ms <= 0L) "Off" else "$ms ms"
            val snapped = ((ms / 50L) * 50L).coerceIn(0L, 500L).toFloat()
            if (sliderJk.value != snapped) sliderJk.value = snapped
        }

        fun updateSizeButtons() {
            val mb = prefs.syncMaxFileSizeMb
            btnSize1.isSelected = (mb == 1)
            btnSize5.isSelected = (mb == 5)
            btnSize10.isSelected = (mb == 10)
            btnSizeAll.isSelected = (mb == 0)
        }

        // Initial values
        updateFontUi(prefs.fontSizeSp)
        updateThemeButtons()
        swRnu.isChecked = prefs.relativeLineNumbers
        swWrap.isChecked = prefs.wordWrap
        swExpandTab.isChecked = prefs.expandTab
        updateTabButtons()
        updateJkUi(prefs.jkTimeoutMs)
        swSkipBinary.isChecked = prefs.syncSkipBinaryFiles
        updateSizeButtons()

        if (hasAllFilesAccess) {
            btnStorage.text = "/sdcard All Files Access: Granted ✓"
            btnStorage.setTextColor(ContextCompat.getColor(context, R.color.vimo_green))
        } else {
            btnStorage.text = "Grant /sdcard All Files Access"
            btnStorage.setTextColor(ContextCompat.getColor(context, R.color.vimo_yellow))
        }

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

        btnThemeDark.setOnClickListener {
            if (!prefs.isDarkTheme) {
                dialog.dismiss()
                onThemeChanged(true)
            }
        }
        btnThemeLight.setOnClickListener {
            if (prefs.isDarkTheme) {
                dialog.dismiss()
                onThemeChanged(false)
            }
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

        btnTab2.setOnClickListener { prefs.tabWidth = 2; updateTabButtons(); onSettingsChanged() }
        btnTab4.setOnClickListener { prefs.tabWidth = 4; updateTabButtons(); onSettingsChanged() }
        btnTab8.setOnClickListener { prefs.tabWidth = 8; updateTabButtons(); onSettingsChanged() }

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
        btnSize1.setOnClickListener { prefs.syncMaxFileSizeMb = 1; updateSizeButtons() }
        btnSize5.setOnClickListener { prefs.syncMaxFileSizeMb = 5; updateSizeButtons() }
        btnSize10.setOnClickListener { prefs.syncMaxFileSizeMb = 10; updateSizeButtons() }
        btnSizeAll.setOnClickListener { prefs.syncMaxFileSizeMb = 0; updateSizeButtons() }

        btnAddLocal.setOnClickListener {
            dialog.dismiss()
            onAddLocalWorkspace()
        }
        btnSync.setOnClickListener {
            dialog.dismiss()
            onOpenCloudSync()
        }
        btnManageWs.setOnClickListener {
            dialog.dismiss()
            onManageWorkspaces()
        }
        btnStorage.setOnClickListener {
            dialog.dismiss()
            onOpenStoragePermission()
        }

        dialog.show()
    }
}
