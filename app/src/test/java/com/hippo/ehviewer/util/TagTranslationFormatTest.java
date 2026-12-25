package com.hippo.ehviewer.util;

import static com.hippo.ehviewer.Settings.TAG_DISPLAY_MODE_EN;
import static com.hippo.ehviewer.Settings.TAG_DISPLAY_MODE_ZH;
import static com.hippo.ehviewer.Settings.TAG_DISPLAY_MODE_ZH_EN;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import com.hippo.ehviewer.Settings;
import com.hippo.ehviewer.client.EhTagDatabase;

import org.junit.Test;

import java.io.IOException;

import okio.Buffer;

public class TagTranslationFormatTest {

    private static final int[] MODES = {TAG_DISPLAY_MODE_EN, TAG_DISPLAY_MODE_ZH, TAG_DISPLAY_MODE_ZH_EN};
    private static final String[] EMPTY = {null, "", "  \t\n", "\u3000\u00a0", "null", " NuLL "};

    // Use real namespace mappings without depending on Android's Base64 decoder in local JVM tests.
    private static EhTagDatabase translations() throws IOException {
        return new EhTagDatabase("test", new Buffer().writeInt(0)) {
            @Override
            public String getTranslation(String key) {
                return switch (key) {
                    case "n:female" -> "女性";
                    case "n:misc" -> "杂项";
                    case "f:long hair" -> "长发";
                    case "n:language" -> "语言";
                    case "l:chinese" -> "中文";
                    case "loc:school" -> "学校";
                    case "long hair" -> "杂项长发";
                    case "f:missing" -> " null ";
                    default -> throw new AssertionError("Unexpected lookup: " + key);
                };
            }
        };
    }

    @Test
    public void legacyShowTagTranslationsOnlySuppliesFallbackMode() {
        for (String unset : new String[]{null, "", "  ", "invalid"}) {
            assertEquals(TAG_DISPLAY_MODE_EN, Settings.sanitizeTagDisplayMode(unset, false));
            assertEquals(TAG_DISPLAY_MODE_ZH, Settings.sanitizeTagDisplayMode(unset, true));
        }
        for (String en : new String[]{"0", " en "}) {
            assertEquals(TAG_DISPLAY_MODE_EN, Settings.sanitizeTagDisplayMode(en, true));
        }
        for (String zh : new String[]{"1", "ZH"}) {
            assertEquals(TAG_DISPLAY_MODE_ZH, Settings.sanitizeTagDisplayMode(zh, false));
        }
        for (String both : new String[]{"2", "zh+en", " ZH_EN "}) {
            assertEquals(TAG_DISPLAY_MODE_ZH_EN, Settings.sanitizeTagDisplayMode(both, false));
        }
    }

    @Test
    public void valuesAndPairsFallBackWithoutDuplicatingEnglish() {
        assertEquals("long hair", TagTranslationUtil.formatValue("long hair", "长发", TAG_DISPLAY_MODE_EN));
        assertEquals("长发", TagTranslationUtil.formatValue("long hair", "长发", TAG_DISPLAY_MODE_ZH));
        assertEquals("长发 (long hair)", TagTranslationUtil.formatValue("long hair", " 长发 ", TAG_DISPLAY_MODE_ZH_EN));
        assertEquals("original", TagTranslationUtil.formatValue("original", " Original ", TAG_DISPLAY_MODE_ZH_EN));
        for (String empty : EMPTY) {
            assertEquals("original", TagTranslationUtil.formatValue("original", empty, TAG_DISPLAY_MODE_ZH_EN));
            assertEquals("female:original", TagTranslationUtil.formatFullPair(
                    "female", empty, "original", empty, TAG_DISPLAY_MODE_ZH_EN));
        }
    }

    @Test
    public void fullTagsAndChipsUseTheSameDisplayMode() throws IOException {
        EhTagDatabase db = translations();
        String tag = "female:long hair";
        assertEquals(tag, TagTranslationUtil.formatTag(tag, db, TAG_DISPLAY_MODE_EN));
        assertEquals("女性:长发", TagTranslationUtil.formatTag(tag, db, TAG_DISPLAY_MODE_ZH));
        assertEquals("女性:长发 (female:long hair)", TagTranslationUtil.formatTag(tag, db, TAG_DISPLAY_MODE_ZH_EN));
        assertEquals("女性:长发 (f:long hair)", TagTranslationUtil.formatTag("f:long hair", db, TAG_DISPLAY_MODE_ZH_EN));
        assertEquals("女性:missing (f:missing)", TagTranslationUtil.formatTag("f:missing", db, TAG_DISPLAY_MODE_ZH_EN));
        assertEquals("long hair", TagTranslationUtil.formatPreviewChipLabel(tag, db, TAG_DISPLAY_MODE_EN));
        assertEquals("长发", TagTranslationUtil.formatPreviewChipLabel(" f:long hair ", db, TAG_DISPLAY_MODE_ZH));
        assertEquals("长发 (long hair)", TagTranslationUtil.formatPreviewChipLabel(tag, db, TAG_DISPLAY_MODE_ZH_EN));
        assertEquals("学校", TagTranslationUtil.formatPreviewChipLabel("loc:school", db, TAG_DISPLAY_MODE_ZH));
        assertEquals("学校", TagTranslationUtil.formatPreviewChipLabel("location:school", db, TAG_DISPLAY_MODE_ZH));
        assertEquals(tag, TagTranslationUtil.formatTag(tag, null, TAG_DISPLAY_MODE_ZH_EN));
        assertEquals("long hair", TagTranslationUtil.formatPreviewChipLabel(tag, null, TAG_DISPLAY_MODE_ZH_EN));
    }

    @Test
    public void unknownNamespacesCannotUseMiscTranslations() throws IOException {
        EhTagDatabase db = translations();
        assertEquals("", EhTagDatabase.namespaceToPrefix("misc"));
        assertNull(EhTagDatabase.namespaceToPrefix("unknown"));
        assertEquals("杂项长发", TagTranslationUtil.formatTag("long hair", db, TAG_DISPLAY_MODE_ZH));
        assertEquals("杂项:杂项长发", TagTranslationUtil.formatTag("misc:long hair", db, TAG_DISPLAY_MODE_ZH));
        assertEquals("杂项长发", TagTranslationUtil.formatPreviewChipLabel("misc:long hair", db, TAG_DISPLAY_MODE_ZH));
        for (int mode : MODES) {
            assertEquals("unknown:long hair", TagTranslationUtil.formatTag("unknown:long hair", db, mode));
            assertEquals("long hair", TagTranslationUtil.formatPreviewChipLabel("unknown:long hair", db, mode));
            assertEquals("long hair", TagTranslationUtil.formatTagBody("unknown", "long hair", db, mode));
            assertEquals("long hair", TagTranslationUtil.formatTagBody(null, "long hair", db, mode));
        }
    }

    @Test
    public void invalidTagsAreSkippedBeforeFormattingOrLookup() throws IOException {
        EhTagDatabase db = translations();
        for (int mode : MODES) {
            for (String empty : EMPTY) {
                assertEquals("", TagTranslationUtil.formatValue(empty, "长发", mode));
                assertEquals("", TagTranslationUtil.formatNamespace(empty, db, mode));
                assertEquals("", TagTranslationUtil.formatTagBody("female", empty, db, mode));
                assertEquals("", TagTranslationUtil.formatFullPair("female", "女性", empty, "长发", mode));
                for (String tag : new String[]{empty, "female:" + empty, empty + ":long hair"}) {
                    assertEquals("", TagTranslationUtil.formatTag(tag, db, mode));
                    assertEquals("", TagTranslationUtil.formatPreviewChipLabel(tag, db, mode));
                }
            }
        }
    }

    @Test
    public void legacyFormattingUsesTheSameValidationAndNamespaceRules() throws IOException {
        EhTagDatabase db = translations();
        assertEquals("unknown:long hair", TagTranslationUtil.getTagCN("unknown:long hair", db));
        assertEquals("long hair", TagTranslationUtil.getTagCNBody(new String[]{"unknown", "long hair"}, db));
        for (String value : EMPTY) {
            assertEquals("", TagTranslationUtil.getTagCN(new String[]{"f", value}, db));
            assertEquals("", TagTranslationUtil.getTagCNBody(new String[]{value}, db));
        }
    }

    @Test
    public void emptyKeysDoNotEnterBinarySearch() throws IOException {
        EhTagDatabase db = new EhTagDatabase("test", new Buffer().writeInt(3).writeUtf8("a\r\n"));
        for (String empty : EMPTY) {
            assertNull(db.getTranslation(empty));
        }
    }

    @Test
    public void bookmarkNamesFollowModeForSuggestionsAndLegacyTranslations() throws IOException {
        EhTagDatabase db = translations();
        String keyword = "f:\"long hair$\"";
        for (String name : new String[]{keyword, "f:long hair", "女性:长发"}) {
            assertEquals("f:long hair", TagTranslationUtil.formatQuickSearchName(name, keyword, db, TAG_DISPLAY_MODE_EN));
            assertEquals("女性:长发", TagTranslationUtil.formatQuickSearchName(name, keyword, db, TAG_DISPLAY_MODE_ZH));
            assertEquals("女性:长发 (f:long hair)",
                    TagTranslationUtil.formatQuickSearchName(name, keyword, db, TAG_DISPLAY_MODE_ZH_EN));
        }
        assertEquals("f:long hair  l:chinese", TagTranslationUtil.formatQuickSearchName(
                "女性:长发  语言:中文", keyword + "  l:\"chinese$\"", db, TAG_DISPLAY_MODE_EN));
        assertEquals("女性:长发", TagTranslationUtil.formatQuickSearchName(
                "female:long hair", "female:long hair", db, TAG_DISPLAY_MODE_ZH));
        assertEquals("f:long hair", TagTranslationUtil.formatQuickSearchName(
                keyword, keyword, null, TAG_DISPLAY_MODE_ZH_EN));
    }

    @Test
    public void bookmarkNamesPreserveCustomTitlesAndComplexQueries() throws IOException {
        EhTagDatabase db = translations();
        for (String title : new String[]{"My picks", "自定义", "书签:收藏", "language:chinese"}) {
            assertEquals(title, TagTranslationUtil.formatQuickSearchName(title, "female:long hair", db, TAG_DISPLAY_MODE_ZH_EN));
        }
        for (String query : new String[]{"artist:one female:two", "f:\"long hair$\" words", "unknown:long hair"}) {
            assertEquals(query, TagTranslationUtil.formatQuickSearchName(query, query, db, TAG_DISPLAY_MODE_ZH));
        }
    }
}
