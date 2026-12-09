package com.hippo.ehviewer.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.hippo.ehviewer.client.EhFilter;
import com.hippo.ehviewer.dao.Filter;
import com.hippo.ehviewer.ui.FilterActivity.SectionedFilterView;
import com.hippo.ehviewer.ui.FilterActivity.TagTranslator;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

public class FilterActivityTest {

    private static Filter newFilter(int mode, String text) {
        Filter filter = new Filter();
        filter.mode = mode;
        filter.text = text;
        filter.enable = true;
        return filter;
    }

    @Test
    public void emptyOrWhitespaceQueryDisplaysAllPopulatedSections() {
        List<Filter> titles = new ArrayList<>();
        titles.add(newFilter(EhFilter.MODE_TITLE, "ai art"));
        List<Filter> uploaders = new ArrayList<>();
        List<Filter> tags = new ArrayList<>();
        tags.add(newFilter(EhFilter.MODE_TAG, "female:glasses"));
        tags.add(newFilter(EhFilter.MODE_TAG, "male:yaoi"));
        List<Filter> namespaces = new ArrayList<>();

        SectionedFilterView view = new SectionedFilterView(
                titles, uploaders, tags, namespaces,
                "标题", "上传者", "标签", "标签组", null);

        // Title header + 1 title + Tag header + 2 tags = 5 rows (empty sections hidden)
        assertEquals(5, view.size());
        assertEquals(SectionedFilterView.MODE_HEADER, view.get(0).mode);
        assertEquals("标题", view.get(0).text);
        assertEquals("ai art", view.get(1).text);
        assertEquals(SectionedFilterView.MODE_HEADER, view.get(2).mode);
        assertEquals("标签", view.get(2).text);
        assertEquals("female:glasses", view.get(3).text);
        assertEquals("male:yaoi", view.get(4).text);

        view.setQuery("   ");
        assertEquals(5, view.size());
    }

    @Test
    public void caseInsensitiveSearchFiltersAcrossSectionsAndHidesEmptyHeaders() {
        List<Filter> titles = new ArrayList<>();
        titles.add(newFilter(EhFilter.MODE_TITLE, "anthology"));
        List<Filter> uploaders = new ArrayList<>();
        uploaders.add(newFilter(EhFilter.MODE_UPLOADER, "AlphaUploader"));
        List<Filter> tags = new ArrayList<>();
        tags.add(newFilter(EhFilter.MODE_TAG, "other:ai generated"));
        tags.add(newFilter(EhFilter.MODE_TAG, "artist:alpha_art"));
        List<Filter> namespaces = new ArrayList<>();
        namespaces.add(newFilter(EhFilter.MODE_TAG_NAMESPACE, "cosplayer"));

        SectionedFilterView view = new SectionedFilterView(
                titles, uploaders, tags, namespaces,
                "标题", "上传者", "标签", "标签组", null);

        view.setQuery("  ALPHA ");

        // Only Uploader (1 match) and Tag (1 match) should be visible -> 4 rows total
        assertEquals(4, view.size());
        assertEquals("上传者", view.get(0).text);
        assertEquals("AlphaUploader", view.get(1).text);
        assertEquals("标签", view.get(2).text);
        assertEquals("artist:alpha_art", view.get(3).text);
    }

    @Test
    public void chineseTranslationQueryMatchesEnglishTagsAndNamespaces() {
        TagTranslator translator = (mode, text) -> {
            if (mode == EhFilter.MODE_TAG && "female:glasses".equals(text)) {
                return "女性:眼镜";
            }
            if (mode == EhFilter.MODE_TAG && "other:ai generated".equals(text)) {
                return "其他:AI 生成";
            }
            if (mode == EhFilter.MODE_TAG_NAMESPACE && "female".equals(text)) {
                return "女性";
            }
            return null;
        };

        List<Filter> titles = new ArrayList<>();
        titles.add(newFilter(EhFilter.MODE_TITLE, "female:glasses")); // Title should only match raw text, not translator
        List<Filter> uploaders = new ArrayList<>();
        List<Filter> tags = new ArrayList<>();
        Filter glassesTag = newFilter(EhFilter.MODE_TAG, "female:glasses");
        tags.add(newFilter(EhFilter.MODE_TAG, "male:yaoi"));
        tags.add(glassesTag);
        List<Filter> namespaces = new ArrayList<>();
        Filter femaleNs = newFilter(EhFilter.MODE_TAG_NAMESPACE, "female");
        namespaces.add(femaleNs);

        SectionedFilterView view = new SectionedFilterView(
                titles, uploaders, tags, namespaces,
                "标题", "上传者", "标签", "标签组", translator);

        view.setQuery("眼镜");
        assertEquals(2, view.size());
        assertEquals("标签", view.get(0).text);
        assertSame(glassesTag, view.get(1));

        view.setQuery("女性");
        assertEquals(4, view.size());
        assertEquals("标签", view.get(0).text);
        assertSame(glassesTag, view.get(1));
        assertEquals("标签组", view.get(2).text);
        assertSame(femaleNs, view.get(3));
    }

    @Test
    public void deletingMatchedItemPreservesUnmatchedItemsAndDistinguishesEmptySearchState() {
        List<Filter> titles = new ArrayList<>();
        List<Filter> uploaders = new ArrayList<>();
        List<Filter> tags = new ArrayList<>();
        Filter yaoi = newFilter(EhFilter.MODE_TAG, "male:yaoi");
        Filter ai = newFilter(EhFilter.MODE_TAG, "other:ai generated");
        Filter glasses = newFilter(EhFilter.MODE_TAG, "female:glasses");
        tags.add(yaoi);
        tags.add(ai);
        tags.add(glasses);
        List<Filter> namespaces = new ArrayList<>();

        SectionedFilterView view = new SectionedFilterView(
                titles, uploaders, tags, namespaces,
                "标题", "上传者", "标签", "标签组", null);

        view.setQuery("glasses");
        assertEquals(2, view.size());
        Filter target = view.get(1);
        assertSame(glasses, target);

        // Simulate deleting the matched item while filtered
        tags.remove(target);
        view.rebuild();

        // Filtered result is now empty, while underlying master list still has 2 items
        assertEquals(0, view.size());
        assertTrue(view.hasAnyFilter());
        assertEquals(2, tags.size());
        assertTrue(tags.contains(yaoi));
        assertTrue(tags.contains(ai));
        assertFalse(tags.contains(glasses));

        // Clearing search restores the remaining 2 items
        view.setQuery("");
        assertEquals(3, view.size());
        assertSame(yaoi, view.get(1));
        assertSame(ai, view.get(2));
    }
}
