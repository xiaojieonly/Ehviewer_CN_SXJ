package com.hippo.lib.yorozuya

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class FileUtilsSanitizeTest {

    @Test
    fun removesForbiddenFilenameCharacters() {
        assertEquals("abcdefghi", FileUtils.sanitizeFilename("a/b:c*d?e\"f<g>h|i"))
    }

    @Test
    fun dropsEmojiAndKeepsSurroundingText() {
        assertEquals("标题完", FileUtils.sanitizeFilename("标题🔞完"))
    }

    @Test
    fun dropsUnpairedHighSurrogate() {
        assertEquals("abcd", FileUtils.sanitizeFilename("ab\uD83Dcd"))
    }

    @Test
    fun dropsControlCharacters() {
        assertEquals("abcd", FileUtils.sanitizeFilename("a\u0000b\u001Fc\u007Fd"))
    }

    @Test
    fun keepsShortChineseTitle() {
        assertEquals("短标题", FileUtils.sanitizeFilename("短标题"))
    }

    @Test
    fun truncatesOnCompleteCodePointBoundary() {
        val kept = "中".repeat(85)
        assertEquals(kept, FileUtils.sanitizeFilename(kept + "中"))
        assertEquals("a".repeat(252) + "中", FileUtils.sanitizeFilename("a".repeat(252) + "中"))
        val truncated = FileUtils.sanitizeFilename("a".repeat(253) + "中" + "\uD83D\uDD1E")
        assertEquals("a".repeat(253), truncated)
        assertFalse(Character.isSurrogate(truncated.last()))
    }

    @Test
    fun trimsWhitespaceAfterFiltering() {
        assertEquals("a", FileUtils.sanitizeFilename("  a  "))
    }
}
