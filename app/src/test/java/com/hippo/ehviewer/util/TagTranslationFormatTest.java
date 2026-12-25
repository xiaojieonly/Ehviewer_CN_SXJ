package com.hippo.ehviewer.util;

import static org.junit.Assert.assertEquals;

import com.hippo.ehviewer.Settings;

import org.junit.Test;

public class TagTranslationFormatTest {

    @Test
    public void testTagDisplayModeSanitizeAndFormatting() {
        assertEquals(Settings.TAG_DISPLAY_MODE_EN, Settings.sanitizeTagDisplayMode("0", true));
        assertEquals(Settings.TAG_DISPLAY_MODE_ZH, Settings.sanitizeTagDisplayMode("1", false));
        assertEquals(Settings.TAG_DISPLAY_MODE_ZH_EN, Settings.sanitizeTagDisplayMode("2", false));
        assertEquals(Settings.TAG_DISPLAY_MODE_ZH_EN, Settings.sanitizeTagDisplayMode("zh+en", false));
        assertEquals(Settings.TAG_DISPLAY_MODE_ZH, Settings.sanitizeTagDisplayMode(null, true));
        assertEquals(Settings.TAG_DISPLAY_MODE_EN, Settings.sanitizeTagDisplayMode(null, false));

        assertEquals("long hair", TagTranslationUtil.formatValue("long hair", "长发", Settings.TAG_DISPLAY_MODE_EN));
        assertEquals("长发", TagTranslationUtil.formatValue("long hair", "长发", Settings.TAG_DISPLAY_MODE_ZH));
        assertEquals("长发 (long hair)", TagTranslationUtil.formatValue("long hair", "长发", Settings.TAG_DISPLAY_MODE_ZH_EN));
        assertEquals("original", TagTranslationUtil.formatValue("original", "null", Settings.TAG_DISPLAY_MODE_ZH));
        assertEquals("original", TagTranslationUtil.formatValue("original", "", Settings.TAG_DISPLAY_MODE_ZH_EN));

        assertEquals("female:long hair", TagTranslationUtil.formatFullPair("female", "女性", "long hair", "长发", Settings.TAG_DISPLAY_MODE_EN));
        assertEquals("女性:长发", TagTranslationUtil.formatFullPair("female", "女性", "long hair", "长发", Settings.TAG_DISPLAY_MODE_ZH));
        assertEquals("女性:长发 (female:long hair)", TagTranslationUtil.formatFullPair("female", "女性", "long hair", "长发", Settings.TAG_DISPLAY_MODE_ZH_EN));
    }
}
