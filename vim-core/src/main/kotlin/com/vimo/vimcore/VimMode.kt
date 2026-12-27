package com.vimo.vimcore

enum class VimMode(val displayName: String) {
    NORMAL("NORMAL"),
    INSERT("INSERT"),
    VISUAL_CHAR("VISUAL"),
    VISUAL_LINE("V-LINE"),
    VISUAL_BLOCK("V-BLOCK"),
    REPLACE("REPLACE"),
    COMMAND("COMMAND"),
    SEARCH_FORWARD("SEARCH /"),
    SEARCH_BACKWARD("SEARCH ?")
}
