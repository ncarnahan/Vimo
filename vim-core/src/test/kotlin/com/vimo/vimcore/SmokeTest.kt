package com.vimo.vimcore

import org.junit.Assert.assertEquals
import org.junit.Test

class SmokeTest {
    @Test
    fun modeDisplayNames() {
        assertEquals("NORMAL", VimMode.NORMAL.displayName)
        assertEquals("V-BLOCK", VimMode.VISUAL_BLOCK.displayName)
    }
}
