package com.vimo.editor.ui

data class VimoTheme(
    val id: String,
    val displayName: String,
    val isDark: Boolean,
    val assetPath: String,
    val bg: Int,
    val surface: Int,
    val surfaceElevated: Int,
    val crust: Int,
    val border: Int,
    val text: Int,
    val textMuted: Int,
    val accent: Int,
    val onAccent: Int,
    val green: Int,
    val mauve: Int,
    val peach: Int,
    val red: Int,
    val yellow: Int
) {
    val cursorColor: Int get() = (accent and 0x00FFFFFF) or 0xAA000000.toInt()
    val visualSelColor: Int get() = (mauve and 0x00FFFFFF) or 0x55000000.toInt()
    val searchMatchColor: Int get() = (yellow and 0x00FFFFFF) or 0x55000000.toInt()
    val activeSearchColor: Int get() = (peach and 0x00FFFFFF) or 0x99000000.toInt()
}

object VimoThemes {
    val CATPPUCCIN_MOCHA = VimoTheme(
        id = "catppuccin_mocha",
        displayName = "Mocha",
        isDark = true,
        assetPath = "textmate/themes/catppuccin_mocha.json",
        bg = 0xFF1E1E2E.toInt(),
        surface = 0xFF181825.toInt(),
        surfaceElevated = 0xFF313244.toInt(),
        crust = 0xFF11111B.toInt(),
        border = 0xFF45475A.toInt(),
        text = 0xFFCDD6F4.toInt(),
        textMuted = 0xFFA6ADC8.toInt(),
        accent = 0xFF89B4FA.toInt(),
        onAccent = 0xFF11111B.toInt(),
        green = 0xFFA6E3A1.toInt(),
        mauve = 0xFFCBA6F7.toInt(),
        peach = 0xFFFAB387.toInt(),
        red = 0xFFF38BA8.toInt(),
        yellow = 0xFFF9E2AF.toInt()
    )

    val GRUVBOX_DARK = VimoTheme(
        id = "gruvbox_dark",
        displayName = "Gruvbox Dark",
        isDark = true,
        assetPath = "textmate/themes/gruvbox_dark.json",
        bg = 0xFF282828.toInt(),
        surface = 0xFF1D2021.toInt(),
        surfaceElevated = 0xFF3C3836.toInt(),
        crust = 0xFF191B1C.toInt(),
        border = 0xFF504945.toInt(),
        text = 0xFFEBDBB2.toInt(),
        textMuted = 0xFFA89984.toInt(),
        accent = 0xFFFABD2F.toInt(),
        onAccent = 0xFF1D2021.toInt(),
        green = 0xFFB8BB26.toInt(),
        mauve = 0xFFD3869B.toInt(),
        peach = 0xFFFE8019.toInt(),
        red = 0xFFFB4934.toInt(),
        yellow = 0xFFFABD2F.toInt()
    )

    val TOKYO_NIGHT = VimoTheme(
        id = "tokyo_night",
        displayName = "Tokyo Night",
        isDark = true,
        assetPath = "textmate/themes/tokyo_night.json",
        bg = 0xFF1A1B26.toInt(),
        surface = 0xFF16161E.toInt(),
        surfaceElevated = 0xFF292E42.toInt(),
        crust = 0xFF13131A.toInt(),
        border = 0xFF3B4261.toInt(),
        text = 0xFFC0CAF5.toInt(),
        textMuted = 0xFF787C99.toInt(),
        accent = 0xFF7AA2F7.toInt(),
        onAccent = 0xFF13131A.toInt(),
        green = 0xFF9ECE6A.toInt(),
        mauve = 0xFFBB9AF7.toInt(),
        peach = 0xFFFF9E64.toInt(),
        red = 0xFFF7768E.toInt(),
        yellow = 0xFFE0AF68.toInt()
    )

    val DRACULA = VimoTheme(
        id = "dracula",
        displayName = "Dracula",
        isDark = true,
        assetPath = "textmate/themes/dracula.json",
        bg = 0xFF282A36.toInt(),
        surface = 0xFF21222C.toInt(),
        surfaceElevated = 0xFF44475A.toInt(),
        crust = 0xFF191A21.toInt(),
        border = 0xFF6272A4.toInt(),
        text = 0xFFF8F8F2.toInt(),
        textMuted = 0xFF8E9CC6.toInt(),
        accent = 0xFFBD93F9.toInt(),
        onAccent = 0xFF191A21.toInt(),
        green = 0xFF50FA7B.toInt(),
        mauve = 0xFFFF79C6.toInt(),
        peach = 0xFFFFB86C.toInt(),
        red = 0xFFFF5555.toInt(),
        yellow = 0xFFF1FA8C.toInt()
    )

    val NORD = VimoTheme(
        id = "nord",
        displayName = "Nord",
        isDark = true,
        assetPath = "textmate/themes/nord.json",
        bg = 0xFF2E3440.toInt(),
        surface = 0xFF272C36.toInt(),
        surfaceElevated = 0xFF3B4252.toInt(),
        crust = 0xFF22262F.toInt(),
        border = 0xFF4C566A.toInt(),
        text = 0xFFECEFF4.toInt(),
        textMuted = 0xFF9BA6BC.toInt(),
        accent = 0xFF88C0D0.toInt(),
        onAccent = 0xFF22262F.toInt(),
        green = 0xFFA3BE8C.toInt(),
        mauve = 0xFFB48EAD.toInt(),
        peach = 0xFFD08770.toInt(),
        red = 0xFFBF616A.toInt(),
        yellow = 0xFFEBCB8B.toInt()
    )

    val CATPPUCCIN_LATTE = VimoTheme(
        id = "catppuccin_latte",
        displayName = "Latte",
        isDark = false,
        assetPath = "textmate/themes/catppuccin_latte.json",
        bg = 0xFFEFF1F5.toInt(),
        surface = 0xFFE6E9EF.toInt(),
        surfaceElevated = 0xFFDCE0E8.toInt(),
        crust = 0xFFD2D6E0.toInt(),
        border = 0xFFBCC0CC.toInt(),
        text = 0xFF4C4F69.toInt(),
        textMuted = 0xFF6C6F85.toInt(),
        accent = 0xFF1E66F5.toInt(),
        onAccent = 0xFFFFFFFF.toInt(),
        green = 0xFF40A02B.toInt(),
        mauve = 0xFF8839EF.toInt(),
        peach = 0xFFFE640B.toInt(),
        red = 0xFFD20F39.toInt(),
        yellow = 0xFFDF8E1D.toInt()
    )

    val GRUVBOX_LIGHT = VimoTheme(
        id = "gruvbox_light",
        displayName = "Gruvbox Light",
        isDark = false,
        assetPath = "textmate/themes/gruvbox_light.json",
        bg = 0xFFFBF1C7.toInt(),
        surface = 0xFFF2E5BC.toInt(),
        surfaceElevated = 0xFFEBDBB2.toInt(),
        crust = 0xFFE5D5AD.toInt(),
        border = 0xFFD5C4A1.toInt(),
        text = 0xFF3C3836.toInt(),
        textMuted = 0xFF7C6F64.toInt(),
        accent = 0xFFAF3A03.toInt(),
        onAccent = 0xFFFBF1C7.toInt(),
        green = 0xFF79740E.toInt(),
        mauve = 0xFF8F3F71.toInt(),
        peach = 0xFFB57614.toInt(),
        red = 0xFF9D0006.toInt(),
        yellow = 0xFFB57614.toInt()
    )

    val SOLARIZED_LIGHT = VimoTheme(
        id = "solarized_light",
        displayName = "Solarized Light",
        isDark = false,
        assetPath = "textmate/themes/solarized_light.json",
        bg = 0xFFFDF6E3.toInt(),
        surface = 0xFFEEE8D5.toInt(),
        surfaceElevated = 0xFFE4DEC9.toInt(),
        crust = 0xFFE0D9C3.toInt(),
        border = 0xFFCFC8B1.toInt(),
        text = 0xFF586E75.toInt(),
        textMuted = 0xFF839496.toInt(),
        accent = 0xFF268BD2.toInt(),
        onAccent = 0xFFFDF6E3.toInt(),
        green = 0xFF859900.toInt(),
        mauve = 0xFF6C71C4.toInt(),
        peach = 0xFFCB4B16.toInt(),
        red = 0xFFDC322F.toInt(),
        yellow = 0xFFB58900.toInt()
    )

    val all: List<VimoTheme> = listOf(
        CATPPUCCIN_MOCHA,
        GRUVBOX_DARK,
        TOKYO_NIGHT,
        DRACULA,
        NORD,
        CATPPUCCIN_LATTE,
        GRUVBOX_LIGHT,
        SOLARIZED_LIGHT
    )

    fun byId(id: String?): VimoTheme =
        all.firstOrNull { it.id == id } ?: CATPPUCCIN_MOCHA
}
