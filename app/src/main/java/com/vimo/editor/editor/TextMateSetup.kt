package com.vimo.editor.editor

import android.content.Context
import io.github.rosemoe.sora.lang.EmptyLanguage
import io.github.rosemoe.sora.lang.Language
import io.github.rosemoe.sora.langs.textmate.TextMateColorScheme
import io.github.rosemoe.sora.langs.textmate.TextMateLanguage
import io.github.rosemoe.sora.langs.textmate.registry.FileProviderRegistry
import io.github.rosemoe.sora.langs.textmate.registry.GrammarRegistry
import io.github.rosemoe.sora.langs.textmate.registry.ThemeRegistry
import io.github.rosemoe.sora.langs.textmate.registry.model.DefaultGrammarDefinition
import io.github.rosemoe.sora.langs.textmate.registry.model.ThemeModel
import io.github.rosemoe.sora.langs.textmate.registry.provider.AssetsFileResolver
import io.github.rosemoe.sora.widget.CodeEditor
import org.eclipse.tm4e.core.registry.IGrammarSource
import org.eclipse.tm4e.core.registry.IThemeSource

object TextMateSetup {
    const val THEME_DARK = "catppuccin_mocha"
    const val THEME_LIGHT = "catppuccin_latte"

    private var initialized = false

    private data class GrammarSpec(
        val name: String,
        val scopeName: String,
        val assetPath: String
    )

    private val grammars = listOf(
        GrammarSpec("markdown", "text.html.markdown", "textmate/grammars/markdown.tmLanguage.json"),
        GrammarSpec("fountain", "text.fountain", "textmate/grammars/fountain.tmLanguage.json"),
        GrammarSpec("kotlin", "source.kotlin", "textmate/grammars/kotlin.tmLanguage.json"),
        GrammarSpec("python", "source.python", "textmate/grammars/python.tmLanguage.json"),
        GrammarSpec("javascript", "source.js", "textmate/grammars/javascript.tmLanguage.json"),
        GrammarSpec("rust", "source.rust", "textmate/grammars/rust.tmLanguage.json"),
        GrammarSpec("cpp", "source.cpp", "textmate/grammars/cpp.tmLanguage.json"),
        GrammarSpec("json", "source.json", "textmate/grammars/json.tmLanguage.json"),
        GrammarSpec("shell", "source.shell", "textmate/grammars/shell.tmLanguage.json"),
        GrammarSpec("yaml", "source.yaml", "textmate/grammars/yaml.tmLanguage.json"),
        GrammarSpec("xml", "text.xml", "textmate/grammars/xml.tmLanguage.json")
    )

    @Synchronized
    fun ensureInitialized(context: Context) {
        if (initialized) return
        val appContext = context.applicationContext
        val assets = appContext.assets

        FileProviderRegistry.getInstance().addFileProvider(AssetsFileResolver(assets))

        val themeRegistry = ThemeRegistry.getInstance()
        loadThemeAsset(themeRegistry, assets, "textmate/themes/catppuccin_mocha.json", THEME_DARK, isDark = true)
        loadThemeAsset(themeRegistry, assets, "textmate/themes/catppuccin_latte.json", THEME_LIGHT, isDark = false)
        themeRegistry.setTheme(THEME_DARK)

        val grammarRegistry = GrammarRegistry.getInstance()
        for (spec in grammars) {
            runCatching {
                val stream = assets.open(spec.assetPath)
                val source = IGrammarSource.fromInputStream(stream, spec.assetPath, null)
                val def = DefaultGrammarDefinition.withGrammarSource(source, spec.name, spec.scopeName)
                grammarRegistry.loadGrammar(def)
            }
        }
        initialized = true
    }

    private fun loadThemeAsset(
        registry: ThemeRegistry,
        assets: android.content.res.AssetManager,
        assetPath: String,
        themeName: String,
        isDark: Boolean
    ) {
        runCatching {
            val stream = assets.open(assetPath)
            val source = IThemeSource.fromInputStream(stream, assetPath, null)
            val model = ThemeModel(source, themeName).apply {
                setDark(isDark)
                load()
            }
            registry.loadTheme(model, false)
        }
    }

    fun applyTheme(editor: CodeEditor, dark: Boolean) {
        val themeName = if (dark) THEME_DARK else THEME_LIGHT
        val themeRegistry = ThemeRegistry.getInstance()
        themeRegistry.setTheme(themeName)
        runCatching {
            editor.colorScheme = TextMateColorScheme.create(themeRegistry)
        }
    }

    fun languageForFileName(fileName: String?): Language {
        val ext = fileName?.substringAfterLast('.', "")?.lowercase().orEmpty()
        val scope = when (ext) {
            "md", "markdown", "mkd" -> "text.html.markdown"
            "fountain", "spmd" -> "text.fountain"
            "kt", "kts", "java", "groovy", "gradle" -> "source.kotlin"
            "py", "pyw" -> "source.python"
            "js", "jsx", "ts", "tsx", "mjs", "cjs" -> "source.js"
            "rs" -> "source.rust"
            "c", "h", "cpp", "cc", "cxx", "hpp", "hh", "go", "cs" -> "source.cpp"
            "json", "jsonl" -> "source.json"
            "sh", "bash", "zsh", "env", "conf", "ini", "properties", "toml" -> "source.shell"
            "yml", "yaml" -> "source.yaml"
            "xml", "html", "htm", "svg", "xhtml" -> "text.xml"
            else -> return EmptyLanguage()
        }
        return runCatching {
            TextMateLanguage.create(scope, false)
        }.getOrElse { EmptyLanguage() }
    }
}
