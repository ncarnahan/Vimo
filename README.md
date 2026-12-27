# Vimo

Native Android text & code editor built in Kotlin with built-in Vim emulation, TextMate syntax highlighting (Sora Editor), shared-storage workspaces, and offline-first Dropbox folder sync — designed to compile directly in Termux on ARM64 Android.

## Architecture
- **`:vim-core`** — Pure JVM Kotlin Vim state machine (zero Android dependencies, fast JUnit tests).
  - Modes: Normal, Insert, Visual Char (`v`), Visual Line (`V`), Visual Block (`Ctrl-v` incl. block `I`/`A`), Replace (`r`/`R`), Command (`:`), Search (`/`, `?`).
  - Grammar: `[count][operator][count](motion | text-object)`, dot-repeat (`.`), grouped undo/redo (`u` / `Ctrl-r`), clipboard-synced unnamed register, search (`/ ? n N * #`), Ex commands (`:w`, `:q`, `:wq`, `:q!`, `:e`, `:<line>`, `:s///g`, `:%s///g`, `:noh`, `:set rnu/nornu/wrap/nowrap`), and timed `jk` → `Esc` in Insert mode.
- **`:app`** — Android Views + Material 3 XML wrapping `Rosemoe/sora-editor` (`0.24.7`) + bundled JetBrains Mono + Catppuccin Mocha/Latte themes + 10 TextMate grammars + hybrid relative line number gutter + workspace file tree, open buffer tabs, quick open, workspace grep, and `SyncProvider` / `DropboxSyncProvider`.

## Building & Installing in Termux
```bash
export ANDROID_HOME="$HOME/android-sdk"
export ANDROID_SDK_ROOT="$HOME/android-sdk"

# Run :vim-core unit tests + build debug APK
gradle :vim-core:test :app:assembleDebug --no-daemon

# Copy APK to Downloads and open Android installer
cp app/build/outputs/apk/debug/app-debug.apk /sdcard/Download/Vimo.apk
termux-open /sdcard/Download/Vimo.apk
```

## Dropbox OAuth2 PKCE Setup (2 minutes, no client secret)
1. Open [Dropbox App Console](https://www.dropbox.com/developers/apps) → **Create app** → **Scoped access** → **Full Dropbox** (or **App folder**).
2. Under **Permissions**, enable `files.metadata.read`, `files.content.read`, `files.content.write` and click **Submit**.
3. Under **Settings → OAuth 2 → Redirect URIs**, add: `vimo://oauth/dropbox`.
4. Paste your **App Key** either in `local.properties` (`dropbox.appKey=...`) before building, or directly inside Vimo's **Sync (`↻`)** dialog.
